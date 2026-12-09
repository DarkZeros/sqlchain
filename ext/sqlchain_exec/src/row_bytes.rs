//! `sqlchain_exec.row_bytes(record)`: the size of a row with every value in it uncompressed, the
//! storage an account pays rent on (`sqlchain.account_state`).
//!
//! PostgreSQL compresses a large value before it stores it, and the compressed size is not the
//! same on every node: a value that holds OIDs (an enum array, a value of a composite type, a
//! range) compresses differently when the OIDs differ, and the OIDs of an account's types differ
//! between nodes. So `pg_column_size()` is not a size nodes can agree on.
//!
//! `row_bytes(t.*)` is what `pg_column_size(t.*)` gives for the same row with nothing in it
//! compressed: the tuple header, the null bitmap, alignment and each value, at the uncompressed
//! size its header records (nothing is decompressed). The layout is PostgreSQL's on a 64-bit
//! machine (pgrx builds for no other), with its constants fixed here, so the size depends only on
//! the values and on the definitions of their types.
//!
//! A value of a composite type can keep a field compressed inside it (`heap_form_tuple` copies
//! fields as they are), so such values, and the arrays, ranges and multiranges that hold them,
//! are walked and their contents measured the same way.
//!
//! The function is called once per row, so it is a plain version-1 C function, and it keeps what
//! it needs to know about the row type's columns in `fn_extra`.

use pgrx::prelude::*;
use pgrx::{pg_sys, PgMemoryContexts};
use std::ffi::{c_char, c_void, CStr};

const MAXALIGN: usize = 8;
const TUPLE_HEADER: usize = 23; // offsetof(HeapTupleHeaderData, t_bits)
const ARRAY_HEADER: usize = 16; // sizeof(ArrayType)
const RANGE_HEADER: usize = 8; // sizeof(RangeType)
const MULTIRANGE_HEADER: usize = 12; // sizeof(MultirangeType)
const VARHDRSZ: usize = 4;
const VARHDRSZ_SHORT: usize = 1;
const VARATT_SHORT_MAX: usize = 0x7F;
const MAX_DEPTH: u32 = 64;

const _: () = assert!(std::mem::offset_of!(pg_sys::HeapTupleHeaderData, t_bits) == TUPLE_HEADER);
const _: () = assert!(std::mem::size_of::<pg_sys::ArrayType>() == ARRAY_HEADER);
const _: () = assert!(std::mem::size_of::<pg_sys::RangeType>() == RANGE_HEADER);

#[pg_guard]
unsafe extern "C-unwind" {
    // utils/multirangetypes.h, which pgrx does not bind.
    fn multirange_deserialize(
        rangetyp: *mut pg_sys::TypeCacheEntry,
        multirange: *const c_void,
        range_count: *mut i32,
        ranges: *mut *mut *mut pg_sys::RangeType,
    );
}

fn align(off: usize, to: usize) -> usize {
    (off + to - 1) & !(to - 1)
}

fn alignment(typalign: c_char) -> usize {
    match typalign as u8 {
        b'c' => 1,
        b's' => 2,
        b'i' => 4,
        _ => 8, // 'd'
    }
}

unsafe fn is_row_type(t: pg_sys::Oid) -> bool {
    t == pg_sys::RECORDOID || pg_sys::get_typtype(t) as u8 == b'c'
}

/// Can a value of type `t` hold a value of a composite type?
unsafe fn holds_row(t: pg_sys::Oid) -> bool {
    crate::type_holds(t, is_row_type, 0)
}

/// How the values of a column, an array element or a range bound are stored.
#[derive(Clone, Copy)]
struct Place {
    typid: pg_sys::Oid,
    len: i16,
    align: usize,
    /// Short (1-byte) headers for varlenas of up to 127 bytes, without alignment: in tuples and
    /// ranges, for types whose storage is not plain; never in arrays.
    packable: bool,
    /// Holds composite values, which can hold compressed fields: walk the value.
    walk: bool,
}

impl Place {
    unsafe fn new(
        typid: pg_sys::Oid,
        len: i16,
        typalign: c_char,
        storage: c_char,
        packs: bool,
    ) -> Place {
        Place {
            typid,
            len,
            align: alignment(typalign),
            packable: packs && len == -1 && storage as u8 != b'p',
            walk: len == -1 && holds_row(typid),
        }
    }

    /// A column (a dropped one keeps its length, alignment and storage).
    unsafe fn column(a: &pg_sys::FormData_pg_attribute) -> Place {
        let typid = if a.attisdropped {
            pg_sys::InvalidOid
        } else {
            a.atttypid
        };
        Place::new(typid, a.attlen, a.attalign, a.attstorage, true)
    }

    /// Size of a value, uncompressed (with a 4-byte header if it is a varlena).
    unsafe fn size(&self, v: pg_sys::Datum, depth: u32) -> usize {
        match self.len {
            n if n > 0 => n as usize,
            -2 => CStr::from_ptr(v.cast_mut_ptr::<c_char>()).to_bytes().len() + 1,
            _ if self.walk => walked_size(v, self.typid, depth),
            _ => pg_sys::toast_raw_datum_size(v),
        }
    }

    /// The offset after a value of `size` bytes stored at `off` (heap_compute_data_size,
    /// datum_compute_size).
    fn after(&self, off: usize, size: usize) -> usize {
        if self.packable && size - VARHDRSZ + VARHDRSZ_SHORT <= VARATT_SHORT_MAX {
            off + size - VARHDRSZ + VARHDRSZ_SHORT
        } else {
            align(off, self.align) + size
        }
    }
}

unsafe fn columns(desc: pg_sys::TupleDesc) -> Vec<Place> {
    (0..(*desc).natts)
        .map(|i| Place::column(&*pg_sys::TupleDescAttr(desc, i)))
        .collect()
}

unsafe fn release(desc: pg_sys::TupleDesc) {
    if (*desc).tdrefcount >= 0 {
        pg_sys::DecrTupleDescRefCount(desc);
    }
}

/// A tuple (a row, or a value of a composite type) with the attributes it holds (fewer than its
/// type has if attributes were added after it was made).
unsafe fn tuple_size(
    td: pg_sys::HeapTupleHeader,
    desc: pg_sys::TupleDesc,
    cols: &[Place],
    depth: u32,
) -> usize {
    let n = (*desc).natts as usize;
    let natts = (((*td).t_infomask2 & pg_sys::HEAP_NATTS_MASK as u16) as usize)
        .min(n)
        .min(cols.len());
    let mut values = vec![pg_sys::Datum::from(0usize); n];
    let mut nulls = vec![true; n];
    let mut tuple: pg_sys::HeapTupleData = std::mem::zeroed();
    tuple.t_len = pgrx::varlena::varsize_any(td.cast()) as u32;
    tuple.t_data = td;
    pg_sys::heap_deform_tuple(&mut tuple, desc, values.as_mut_ptr(), nulls.as_mut_ptr());
    let mut off = 0;
    let mut has_null = false;
    for i in 0..natts {
        if nulls[i] {
            has_null = true;
        } else {
            off = cols[i].after(off, cols[i].size(values[i], depth));
        }
    }
    align(
        TUPLE_HEADER + if has_null { natts.div_ceil(8) } else { 0 },
        MAXALIGN,
    ) + off
}

/// A varlena value of a type that holds composite values.
unsafe fn walked_size(v: pg_sys::Datum, t: pg_sys::Oid, depth: u32) -> usize {
    if depth >= MAX_DEPTH {
        error!(
            "row_bytes: a value nested more than {} levels deep",
            MAX_DEPTH
        );
    }
    let raw = v.cast_mut_ptr::<pg_sys::varlena>();
    let p = pg_sys::pg_detoast_datum(raw);
    let base = pg_sys::getBaseType(t);
    let size = if is_row_type(base) {
        composite_size(p.cast(), depth + 1)
    } else if pg_sys::get_element_type(base) != pg_sys::InvalidOid {
        array_size(p.cast(), depth + 1)
    } else {
        match pg_sys::get_typtype(base) as u8 {
            b'r' => range_size(p.cast(), base, depth + 1),
            b'm' => multirange_size(p.cast(), base, depth + 1),
            _ => pg_sys::toast_raw_datum_size(pg_sys::Datum::from(p)),
        }
    };
    if p != raw {
        pg_sys::pfree(p.cast());
    }
    size
}

unsafe fn composite_size(td: pg_sys::HeapTupleHeader, depth: u32) -> usize {
    let desc = pg_sys::lookup_rowtype_tupdesc(
        pg_sys::HeapTupleHeaderGetTypeId(td),
        pg_sys::HeapTupleHeaderGetTypMod(td),
    );
    let size = tuple_size(td, desc, &columns(desc), depth);
    release(desc);
    size
}

/// construct_md_array: the header, the dimensions, the null bitmap if there are NULLs, then each
/// element (with a 4-byte header if it is a varlena) padded to its alignment.
unsafe fn array_size(a: *mut pg_sys::ArrayType, depth: u32) -> usize {
    let elem = (*a).elemtype;
    let (mut len, mut byval, mut typalign) = (0i16, false, 0 as c_char);
    pg_sys::get_typlenbyvalalign(elem, &mut len, &mut byval, &mut typalign);
    let place = Place::new(elem, len, typalign, b'p' as c_char, false);
    let (mut elems, mut nulls, mut n) = (std::ptr::null_mut(), std::ptr::null_mut(), 0);
    pg_sys::deconstruct_array(
        a, elem, len as i32, byval, typalign, &mut elems, &mut nulls, &mut n,
    );
    let mut data = 0;
    let mut has_null = false;
    for i in 0..n as usize {
        if *nulls.add(i) {
            has_null = true;
        } else {
            data += align(place.size(*elems.add(i), depth), place.align);
        }
    }
    let n = n as usize;
    align(
        ARRAY_HEADER + 8 * (*a).ndim as usize + if has_null { n.div_ceil(8) } else { 0 },
        MAXALIGN,
    ) + data
}

/// range_serialize: the header, the bounds that are not infinite, a flags byte.
unsafe fn range_size(r: *mut pg_sys::RangeType, t: pg_sys::Oid, depth: u32) -> usize {
    let tc = pg_sys::lookup_type_cache(t, pg_sys::TYPECACHE_RANGE_INFO as i32);
    let sub = (*tc).rngelemtype;
    let place = Place::new(
        (*sub).type_id,
        (*sub).typlen,
        (*sub).typalign,
        (*sub).typstorage,
        true,
    );
    let (mut lower, mut upper, mut empty) = (
        pg_sys::RangeBound::default(),
        pg_sys::RangeBound::default(),
        false,
    );
    pg_sys::range_deserialize(tc, r, &mut lower, &mut upper, &mut empty);
    let mut off = RANGE_HEADER;
    if !empty {
        for b in [&lower, &upper] {
            if !b.infinite {
                off = place.after(off, place.size(b.val, depth));
            }
        }
    }
    off + 1
}

/// multirange_size_estimate: the header, an item for each range but the first and a flags byte
/// for each, padded; then the bounds of each range, padded to the subtype's alignment.
unsafe fn multirange_size(m: *mut c_void, t: pg_sys::Oid, depth: u32) -> usize {
    let tc = pg_sys::lookup_type_cache(t, pg_sys::TYPECACHE_MULTIRANGE_INFO as i32);
    let rt = (*tc).rngtype;
    let to = alignment((*(*rt).rngelemtype).typalign);
    let (mut count, mut ranges) = (0i32, std::ptr::null_mut());
    multirange_deserialize(rt, m, &mut count, &mut ranges);
    let n = count as usize;
    let mut size = align(MULTIRANGE_HEADER + n.saturating_sub(1) * 4 + n, to);
    for i in 0..n {
        size += align(
            range_size(*ranges.add(i), (*rt).type_id, depth) - RANGE_HEADER - 1,
            to,
        );
    }
    size
}

/// The columns of the row type last seen by one call site, and which definition of it they are.
struct RowType {
    typid: pg_sys::Oid,
    typmod: i32,
    identifier: u64,
    columns: Vec<Place>,
}

#[no_mangle]
pub extern "C" fn pg_finfo_row_bytes() -> &'static pg_sys::Pg_finfo_record {
    const V1: pg_sys::Pg_finfo_record = pg_sys::Pg_finfo_record { api_version: 1 };
    &V1
}

/// `row_bytes(record) RETURNS bigint`, strict.
#[no_mangle]
#[pg_guard]
pub unsafe extern "C-unwind" fn row_bytes(fcinfo: pg_sys::FunctionCallInfo) -> pg_sys::Datum {
    let raw: *mut pg_sys::varlena = pgrx::fcinfo::pg_getarg_datum_raw(fcinfo, 0).cast_mut_ptr();
    let td: pg_sys::HeapTupleHeader = pg_sys::pg_detoast_datum(raw).cast();
    let typid = pg_sys::HeapTupleHeaderGetTypeId(td);
    let typmod = pg_sys::HeapTupleHeaderGetTypMod(td);
    let identifier = if typid == pg_sys::RECORDOID {
        pg_sys::assign_record_type_identifier(typid, typmod)
    } else {
        (*pg_sys::lookup_type_cache(typid, pg_sys::TYPECACHE_TUPDESC as i32)).tupDesc_identifier
    };
    let desc = pg_sys::lookup_rowtype_tupdesc(typid, typmod);
    let flinfo = (*fcinfo).flinfo;
    let mut seen = (*flinfo).fn_extra as *mut RowType;
    if seen.is_null()
        || (*seen).typid != typid
        || (*seen).typmod != typmod
        || (*seen).identifier != identifier
    {
        let row = RowType {
            typid,
            typmod,
            identifier,
            columns: columns(desc),
        };
        seen = PgMemoryContexts::For((*flinfo).fn_mcxt).leak_and_drop_on_delete(row);
        (*flinfo).fn_extra = seen.cast();
    }
    let size = tuple_size(td, desc, &(*seen).columns, 0);
    release(desc);
    if td.cast() != raw {
        pg_sys::pfree(td.cast());
    }
    pg_sys::Datum::from(size as i64)
}

pgrx::extension_sql!(
    r#"
CREATE FUNCTION row_bytes(record) RETURNS bigint
  LANGUAGE c STABLE STRICT PARALLEL SAFE AS 'MODULE_PATHNAME', 'row_bytes';
"#,
    name = "row_bytes"
);
