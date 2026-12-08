//! `sqlchain_exec.set_hash(text)`: the SHA-256 of a multiset of values, for the contents of a
//! table (`sqlchain.account_state`).
//!
//! Each value's bytes (UTF-8: nodes' databases are UTF8) are hashed on their own, the 32-byte
//! digests are sorted, and the result is the SHA-256 of the sorted digests. The same rows in any
//! order give the same hash, and two different multisets would need a SHA-256 collision to give
//! the same one. Unlike `sha256(string_agg(x, … ORDER BY x))` it does not sort the values
//! themselves or build one large string (which fails past 1 GB), and it keeps 32 bytes per row.
//!
//! No rows give the SHA-256 of nothing, like an empty `string_agg`. NULLs are skipped.
//!
//! The transition function is called once per row, so it is a plain version-1 C function: the
//! argument handling of `#[pg_extern]` costs more than hashing a short row.

use pgrx::prelude::*;
use pgrx::{pg_sys, Internal, PgMemoryContexts};
use sha2::{Digest, Sha256};

type Digests = Vec<[u8; 32]>;

#[no_mangle]
pub extern "C" fn pg_finfo_set_hash_add() -> &'static pg_sys::Pg_finfo_record {
    const V1: pg_sys::Pg_finfo_record = pg_sys::Pg_finfo_record { api_version: 1 };
    &V1
}

/// Transition function `set_hash_add(internal, text) RETURNS internal`: adds the digest of the
/// value. The state is a `Digests` in the aggregate's memory context, dropped with it.
#[no_mangle]
#[pg_guard]
pub unsafe extern "C-unwind" fn set_hash_add(fcinfo: pg_sys::FunctionCallInfo) -> pg_sys::Datum {
    let mut agg_context: pg_sys::MemoryContext = std::ptr::null_mut();
    if pg_sys::AggCheckCallContext(fcinfo, &mut agg_context) == 0 {
        error!("set_hash_add can only be called by the aggregate set_hash");
    }
    let state: *mut Digests = if pgrx::fcinfo::pg_arg_is_null(fcinfo, 0) {
        PgMemoryContexts::For(agg_context).leak_and_drop_on_delete(Digests::new())
    } else {
        pgrx::fcinfo::pg_getarg_datum_raw(fcinfo, 0).cast_mut_ptr()
    };
    if !pgrx::fcinfo::pg_arg_is_null(fcinfo, 1) {
        let raw: *mut pg_sys::varlena = pgrx::fcinfo::pg_getarg_datum_raw(fcinfo, 1).cast_mut_ptr();
        let value = pg_sys::pg_detoast_datum_packed(raw);
        (*state).push(Sha256::digest(pgrx::varlena::varlena_to_byte_slice(value)).into());
        if value != raw {
            pg_sys::pfree(value.cast());
        }
    }
    pg_sys::Datum::from(state)
}

/// Final function: sorts the digests (in place: sorting again gives the same order) and hashes them.
#[pg_extern(immutable, parallel_safe)]
fn set_hash_final(mut state: Internal) -> Vec<u8> {
    let mut h = Sha256::new();
    if let Some(digests) = unsafe { state.get_mut::<Digests>() } {
        digests.sort_unstable();
        for d in digests.iter() {
            h.update(d);
        }
    }
    h.finalize().to_vec()
}

pgrx::extension_sql!(
    r#"
CREATE FUNCTION set_hash_add(internal, text) RETURNS internal
  LANGUAGE c IMMUTABLE PARALLEL SAFE AS 'MODULE_PATHNAME', 'set_hash_add';
CREATE AGGREGATE set_hash(text) (
  SFUNC = set_hash_add, STYPE = internal,
  FINALFUNC = set_hash_final, FINALFUNC_MODIFY = READ_WRITE
);
"#,
    name = "set_hash",
    requires = [set_hash_final]
);
