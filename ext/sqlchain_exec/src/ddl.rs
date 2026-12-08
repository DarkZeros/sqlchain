//! Determinism of DDL: the expressions that DDL stores or evaluates, and collations.
//!
//! The parse-analysis hook (`determinism_walker`) sees the queries of account SQL, but not the
//! expressions inside utility statements:
//!
//! * column defaults and generated columns;
//! * CHECK constraints of tables and domains;
//! * index expressions and predicates;
//! * policies and trigger conditions;
//! * function parameter defaults and `BEGIN ATOMIC` bodies;
//! * domain defaults and statistics expressions;
//! * partition keys and bounds;
//! * `ALTER COLUMN … TYPE … USING`.
//!
//! The statement itself evaluates several of these: ALTER TABLE fills a new column, validates a
//! constraint or rewrites the table, CREATE INDEX builds the index. So the check has to come
//! first. If it raised its error only at the end of the command, a node-local value could
//! already have made the command fail with another error on some nodes, and SQL can catch
//! errors and act on which one it got.
//!
//! * **Stored expressions** are checked by the object access hook. PostgreSQL calls it once the
//!   catalog row is written, before the expression is used.
//! * **Evaluated but not stored** (`USING`, partition bounds): analysed here, as PostgreSQL will
//!   analyse them, before the statement runs.
//! * **Partition key expressions** are stored without a hook call. They are checked when
//!   CREATE TABLE returns, before the table can hold a row. So are the types of hash partition
//!   keys: enums and aclitems hash differently on each node.
//!
//! Collations: only those that sort and compare the same on every machine are allowed
//! (`portable_collation`).

use pgrx::pg_sys::{self, Datum, Oid};
use pgrx::{pg_guard, PgList};
use std::ffi::{c_char, c_int, c_void, CStr};

static mut PREV_OBJECT_ACCESS_HOOK: pg_sys::object_access_hook_type = None;
static mut PREV_PROCESS_UTILITY_HOOK: pg_sys::ProcessUtility_hook_type = None;

pub(crate) unsafe fn install_hooks() {
    PREV_OBJECT_ACCESS_HOOK = pg_sys::object_access_hook;
    pg_sys::object_access_hook = Some(object_access);
    PREV_PROCESS_UTILITY_HOOK = pg_sys::ProcessUtility_hook;
    pg_sys::ProcessUtility_hook = Some(process_utility);
}

// ---------------------------------------------------------------------------------------------
// Collations
// ---------------------------------------------------------------------------------------------

/// `POSIX_COLLATION_OID` (pg_collation.dat), missing from pgrx's bindings.
const POSIX_COLLATION_OID: Oid = Oid::from_u32(951);

/// Does collation `c` sort, compare and change case the same way on every machine?
///
/// * Yes for C and POSIX: they compare bytes and know only ASCII letters.
/// * Yes for the builtin provider's collations: they compare code points and take character
///   properties from Unicode tables compiled into PostgreSQL.
/// * No for ICU collations and the C library's locales: they follow the library installed on
///   the machine, which differs between systems and changes between versions.
///
/// The database default collation is checked when the node is set up
/// (`sqlchain.apply_database_settings`).
pub(crate) unsafe fn portable_collation(c: Oid) -> bool {
    if c == pg_sys::InvalidOid
        || c == pg_sys::DEFAULT_COLLATION_OID
        || c == pg_sys::C_COLLATION_OID
        || c == POSIX_COLLATION_OID
    {
        return true;
    }
    let cache = pg_sys::SysCacheIdentifier::COLLOID as c_int;
    let tup = pg_sys::SearchSysCache1(cache, Datum::from(c));
    if tup.is_null() {
        return true; // no such collation: nothing can use it
    }
    let form = pg_sys::heap_tuple_get_struct::<pg_sys::FormData_pg_collation>(tup);
    let is_c = |attnum: u32| {
        let mut isnull = false;
        let d = pg_sys::SysCacheGetAttr(cache, tup, attnum as i16, &mut isnull);
        !isnull && {
            let s = CStr::from_ptr(pg_sys::text_to_cstring(d.cast_mut_ptr()));
            s == c"C" || s == c"POSIX"
        }
    };
    let ok = match (*form).collprovider as u8 {
        pg_sys::COLLPROVIDER_BUILTIN => true,
        pg_sys::COLLPROVIDER_LIBC => {
            is_c(pg_sys::Anum_pg_collation_collcollate) && is_c(pg_sys::Anum_pg_collation_collctype)
        }
        _ => false,
    };
    pg_sys::ReleaseSysCache(tup);
    ok
}

pub(crate) unsafe fn check_collation(c: Oid) {
    if !portable_collation(c) {
        let name = pg_sys::get_collation_name(c);
        let name = if name.is_null() { c.to_u32().to_string() } else { crate::cstring(name) };
        pgrx::error!(
            "collation \"{}\" is not allowed in transactions: its order and case rules depend on the machine",
            name
        );
    }
}

/// `sqlchain_exec.portable_collation(collation)`, for the DDL guard: columns, indexes, domains,
/// ranges and partition keys may only use such collations.
#[pgrx::pg_extern(stable, parallel_safe, name = "portable_collation")]
fn portable_collation_sql(c: Oid) -> bool {
    unsafe { portable_collation(c) }
}

// ---------------------------------------------------------------------------------------------
// Stored expressions: the object access hook
// ---------------------------------------------------------------------------------------------

// Catalogs and indexes (src/include/catalog/*.h, PostgreSQL 18), where pgrx has no binding.
const ATTR_DEFAULT_RELATION_ID: u32 = 2604;
const ATTR_DEFAULT_INDEX_ID: u32 = 2656; // (adrelid, adnum)
const CONSTRAINT_RELATION_ID: u32 = 2606;
const CONSTRAINT_OID_INDEX_ID: u32 = 2667;
const POLICY_RELATION_ID: u32 = 3256;
const POLICY_OID_INDEX_ID: u32 = 3257;
const STATISTIC_EXT_RELATION_ID: u32 = 3381;
const STATISTIC_EXT_OID_INDEX_ID: u32 = 3380;
const PARTITIONED_RELATION_ID: u32 = 3350;
const PARTITIONED_RELID_INDEX_ID: u32 = 3351; // (partrelid)

/// After an object is created or altered: check the expressions its catalog row holds.
#[pg_guard]
unsafe extern "C-unwind" fn object_access(
    access: pg_sys::ObjectAccessType::Type,
    class_id: Oid,
    object_id: Oid,
    sub_id: c_int,
    arg: *mut c_void,
) {
    if let Some(prev) = PREV_OBJECT_ACCESS_HOOK {
        prev(access, class_id, object_id, sub_id, arg);
    }
    if (access == pg_sys::ObjectAccessType::OAT_POST_CREATE
        || access == pg_sys::ObjectAccessType::OAT_POST_ALTER)
        && crate::guard_active()
    {
        check_stored_expressions(class_id, object_id, sub_id);
    }
}

unsafe fn check_stored_expressions(class_id: Oid, object_id: Oid, sub_id: c_int) {
    let by_oid = |catalog: u32, index: u32, columns: &[&CStr]| {
        walk_catalog_expressions(catalog, index, &[(1, pg_sys::F_OIDEQ, Datum::from(object_id))], columns)
    };
    match class_id.to_u32() {
        // The object is the column: (relation, attnum).
        ATTR_DEFAULT_RELATION_ID => walk_catalog_expressions(
            ATTR_DEFAULT_RELATION_ID,
            ATTR_DEFAULT_INDEX_ID,
            &[
                (2, pg_sys::F_OIDEQ, Datum::from(object_id)),
                (3, pg_sys::F_INT2EQ, Datum::from(sub_id as i16)),
            ],
            &[c"adbin"],
        ),
        CONSTRAINT_RELATION_ID => by_oid(CONSTRAINT_RELATION_ID, CONSTRAINT_OID_INDEX_ID, &[c"conbin"]),
        POLICY_RELATION_ID => by_oid(POLICY_RELATION_ID, POLICY_OID_INDEX_ID, &[c"polqual", c"polwithcheck"]),
        STATISTIC_EXT_RELATION_ID => by_oid(STATISTIC_EXT_RELATION_ID, STATISTIC_EXT_OID_INDEX_ID, &[c"stxexprs"]),
        // A relation: if it is an index, its pg_index row (written before the hook is called,
        // read before the index is built).
        x if x == pg_sys::RelationRelationId.to_u32() && sub_id == 0 => by_oid(
            pg_sys::IndexRelationId.to_u32(),
            pg_sys::IndexRelidIndexId,
            &[c"indexprs", c"indpred"],
        ),
        x if x == pg_sys::TriggerRelationId.to_u32() => {
            by_oid(x, pg_sys::TriggerOidIndexId, &[c"tgqual"])
        }
        x if x == pg_sys::ProcedureRelationId.to_u32() => {
            by_oid(x, pg_sys::ProcedureOidIndexId, &[c"proargdefaults", c"prosqlbody"])
        }
        x if x == pg_sys::TypeRelationId.to_u32() => by_oid(x, pg_sys::TypeOidIndexId, &[c"typdefaultbin"]),
        _ => {}
    }
}

/// Walk the node trees in `columns` of the rows of `catalog` that `keys` (attribute number,
/// equality function, value) find through `index`. The scan uses SnapshotSelf: the hooks run
/// before the command counter advances, so the new row is not visible to other snapshots yet.
unsafe fn walk_catalog_expressions(catalog: u32, index: u32, keys: &[(i16, u32, Datum)], columns: &[&CStr]) {
    let catalog = Oid::from(catalog);
    let rel = pg_sys::table_open(catalog, pg_sys::AccessShareLock as pg_sys::LOCKMODE);
    let mut skeys: Vec<pg_sys::ScanKeyData> = vec![std::mem::zeroed(); keys.len()];
    for (skey, &(attnum, proc_, value)) in skeys.iter_mut().zip(keys) {
        pg_sys::ScanKeyInit(skey, attnum, pg_sys::BTEqualStrategyNumber as u16, Oid::from(proc_), value);
    }
    let scan = pg_sys::systable_beginscan(
        rel,
        Oid::from(index),
        true,
        &raw mut pg_sys::SnapshotSelfData,
        skeys.len() as c_int,
        skeys.as_mut_ptr(),
    );
    loop {
        let tup = pg_sys::systable_getnext(scan);
        if tup.is_null() {
            break;
        }
        for column in columns {
            let attnum = pg_sys::get_attnum(catalog, column.as_ptr());
            let mut isnull = false;
            let d = pg_sys::heap_getattr(tup, attnum as i32, (*rel).rd_att, &mut isnull);
            if !isnull {
                let tree = pg_sys::stringToNode(pg_sys::text_to_cstring(d.cast_mut_ptr()));
                crate::determinism_walker(tree.cast(), std::ptr::null_mut());
            }
        }
    }
    pg_sys::systable_endscan(scan);
    pg_sys::table_close(rel, pg_sys::AccessShareLock as pg_sys::LOCKMODE);
}

// ---------------------------------------------------------------------------------------------
// Evaluated expressions: the utility hook
// ---------------------------------------------------------------------------------------------

#[pg_guard]
#[allow(clippy::too_many_arguments)]
unsafe extern "C-unwind" fn process_utility(
    pstmt: *mut pg_sys::PlannedStmt,
    query_string: *const c_char,
    read_only_tree: bool,
    context: pg_sys::ProcessUtilityContext::Type,
    params: pg_sys::ParamListInfo,
    query_env: *mut pg_sys::QueryEnvironment,
    dest: *mut pg_sys::DestReceiver,
    qc: *mut pg_sys::QueryCompletion,
) {
    let active = crate::guard_active();
    let stmt = (*pstmt).utilityStmt;
    if active {
        check_before(stmt, query_string);
    }
    match PREV_PROCESS_UTILITY_HOOK {
        Some(prev) => prev(pstmt, query_string, read_only_tree, context, params, query_env, dest, qc),
        None => pg_sys::standard_ProcessUtility(
            pstmt, query_string, read_only_tree, context, params, query_env, dest, qc,
        ),
    }
    if active {
        check_after(stmt);
    }
}

/// The parts of a CREATE TABLE or ALTER TABLE statement that the statement evaluates without
/// storing them: analysed (on a copy) and walked before the statement runs.
unsafe fn check_before(stmt: *mut pg_sys::Node, query: *const c_char) {
    use pg_sys::NodeTag::*;
    match (*stmt).type_ {
        // CreateForeignTableStmt begins with a CreateStmt.
        T_CreateStmt | T_CreateForeignTableStmt => {
            check_partition_bound((*(stmt as *mut pg_sys::CreateStmt)).partbound, query)
        }
        T_AlterTableStmt => {
            let at = stmt as *mut pg_sys::AlterTableStmt;
            let mut rel: Option<pg_sys::Relation> = None;
            for cmd in PgList::<pg_sys::AlterTableCmd>::from_pg((*at).cmds).iter_ptr() {
                let def = (*cmd).def;
                match (*cmd).subtype {
                    pg_sys::AlterTableType::AT_AlterColumnType => {
                        let using = (*(def as *mut pg_sys::ColumnDef)).raw_default;
                        if using.is_null() {
                            continue;
                        }
                        let r = match rel {
                            Some(r) => r,
                            None => match open_altered_table(at) {
                                Some(r) => *rel.insert(r),
                                None => return, // IF EXISTS and there is none
                            },
                        };
                        check_using(r, using, query);
                    }
                    pg_sys::AlterTableType::AT_AttachPartition if !def.is_null() => {
                        check_partition_bound((*(def as *mut pg_sys::PartitionCmd)).bound, query)
                    }
                    _ => {}
                }
            }
            if let Some(r) = rel {
                pg_sys::relation_close(r, pg_sys::NoLock as pg_sys::LOCKMODE);
            }
        }
        _ => {}
    }
}

/// ALTER TABLE's relation, locked as ALTER TABLE will lock it (so it does not wait again, and
/// no lock is upgraded), and only if the user owns it (as ALTER TABLE requires).
unsafe fn open_altered_table(at: *mut pg_sys::AlterTableStmt) -> Option<pg_sys::Relation> {
    let lockmode = pg_sys::AlterTableGetLockLevel((*at).cmds);
    let flags = if (*at).missing_ok { pg_sys::RVROption::RVR_MISSING_OK } else { 0 };
    let relid = pg_sys::RangeVarGetRelidExtended(
        (*at).relation,
        lockmode,
        flags,
        Some(owns_relation),
        std::ptr::null_mut(),
    );
    (relid != pg_sys::InvalidOid).then(|| pg_sys::relation_open(relid, pg_sys::NoLock as pg_sys::LOCKMODE))
}

#[pg_guard]
unsafe extern "C-unwind" fn owns_relation(
    relation: *const pg_sys::RangeVar,
    rel_id: Oid,
    old_rel_id: Oid,
    arg: *mut c_void,
) {
    pg_sys::RangeVarCallbackOwnsRelation(relation, rel_id, old_rel_id, arg);
}

/// `ALTER COLUMN … TYPE … USING expr`: analysed against the table, as transformAlterTableStmt
/// does, and walked. The expression is evaluated for every row and never stored.
unsafe fn check_using(rel: pg_sys::Relation, using: *mut pg_sys::Node, query: *const c_char) {
    let pstate = pg_sys::make_parsestate(std::ptr::null_mut());
    (*pstate).p_sourcetext = query;
    let nsitem = pg_sys::addRangeTableEntryForRelation(
        pstate,
        rel,
        pg_sys::AccessShareLock as c_int,
        std::ptr::null_mut(),
        false,
        true,
    );
    pg_sys::addNSItemToQuery(pstate, nsitem, false, true, true);
    let expr = pg_sys::transformExpr(
        pstate,
        pg_sys::copyObjectImpl(using.cast()).cast(),
        pg_sys::ParseExprKind::EXPR_KIND_ALTER_COL_TRANSFORM,
    );
    pg_sys::assign_expr_collations(pstate, expr);
    crate::determinism_walker(expr, std::ptr::null_mut());
    pg_sys::free_parsestate(pstate);
}

/// `FOR VALUES …`: each bound is analysed and evaluated once, when the partition is created or
/// attached, and stored as a constant.
unsafe fn check_partition_bound(spec: *mut pg_sys::PartitionBoundSpec, query: *const c_char) {
    if spec.is_null() {
        return;
    }
    for list in [(*spec).listdatums, (*spec).lowerdatums, (*spec).upperdatums] {
        for value in PgList::<pg_sys::Node>::from_pg(list).iter_ptr() {
            // MINVALUE and MAXVALUE are column references; any other is an error PostgreSQL raises.
            if (*value).type_ == pg_sys::NodeTag::T_ColumnRef {
                continue;
            }
            let pstate = pg_sys::make_parsestate(std::ptr::null_mut());
            (*pstate).p_sourcetext = query;
            let expr = pg_sys::transformExpr(
                pstate,
                pg_sys::copyObjectImpl(value.cast()).cast(),
                pg_sys::ParseExprKind::EXPR_KIND_PARTITION_BOUND,
            );
            pg_sys::assign_expr_collations(pstate, expr);
            crate::determinism_walker(expr, std::ptr::null_mut());
            pg_sys::free_parsestate(pstate);
        }
    }
}

/// After CREATE TABLE … PARTITION BY: the partition key expressions (stored with no hook call).
/// A partitioned table holds no rows of its own, and has no partitions yet.
unsafe fn check_after(stmt: *mut pg_sys::Node) {
    use pg_sys::NodeTag::*;
    if !matches!((*stmt).type_, T_CreateStmt | T_CreateForeignTableStmt) {
        return;
    }
    let create = stmt as *mut pg_sys::CreateStmt;
    if (*create).partspec.is_null() {
        return;
    }
    let relid = pg_sys::RangeVarGetRelidExtended(
        (*create).relation,
        pg_sys::NoLock as pg_sys::LOCKMODE,
        pg_sys::RVROption::RVR_MISSING_OK,
        None,
        std::ptr::null_mut(),
    );
    if relid != pg_sys::InvalidOid {
        walk_catalog_expressions(
            PARTITIONED_RELATION_ID,
            PARTITIONED_RELID_INDEX_ID,
            &[(1, pg_sys::F_OIDEQ, Datum::from(relid))],
            &[c"partexprs"],
        );
        if (*(*create).partspec).strategy == pg_sys::PartitionStrategy::PARTITION_STRATEGY_HASH {
            check_hash_partition_key(relid);
        }
    }
}

/// Hash partitioning puts each row in the partition its key hashes to. A key that holds an enum
/// or an aclitem hashes OIDs (`crate::hash_is_node_local`), which differ between nodes: each
/// node would put the same row in another partition. The key is read from pg_partitioned_table
/// as written (SnapshotSelf), like its expressions.
unsafe fn check_hash_partition_key(relid: Oid) {
    let catalog = Oid::from(PARTITIONED_RELATION_ID);
    let rel = pg_sys::table_open(catalog, pg_sys::AccessShareLock as pg_sys::LOCKMODE);
    let mut skey: pg_sys::ScanKeyData = std::mem::zeroed();
    pg_sys::ScanKeyInit(
        &mut skey,
        1,
        pg_sys::BTEqualStrategyNumber as u16,
        Oid::from(pg_sys::F_OIDEQ),
        Datum::from(relid),
    );
    let scan = pg_sys::systable_beginscan(
        rel,
        Oid::from(PARTITIONED_RELID_INDEX_ID),
        true,
        &raw mut pg_sys::SnapshotSelfData,
        1,
        &mut skey,
    );
    let tup = pg_sys::systable_getnext(scan);
    if !tup.is_null() {
        let column = |name: &CStr| {
            let mut isnull = false;
            let attnum = pg_sys::get_attnum(catalog, name.as_ptr());
            let d = pg_sys::heap_getattr(tup, attnum as i32, (*rel).rd_att, &mut isnull);
            (!isnull).then_some(d)
        };
        // A key column's attribute number, or 0 for the next of the key expressions.
        let attrs = column(c"partattrs").expect("partattrs").cast_mut_ptr::<pg_sys::int2vector>();
        let exprs = column(c"partexprs").map_or(std::ptr::null_mut(), |d| {
            pg_sys::stringToNode(pg_sys::text_to_cstring(d.cast_mut_ptr())).cast::<pg_sys::List>()
        });
        let exprs = PgList::<pg_sys::Node>::from_pg(exprs);
        let mut exprs = exprs.iter_ptr();
        for &attnum in (*attrs).values.as_slice((*attrs).dim1 as usize) {
            let t = if attnum != 0 {
                pg_sys::get_atttype(relid, attnum)
            } else {
                pg_sys::exprType(exprs.next().expect("partition key expression"))
            };
            if crate::hash_is_node_local(t) {
                pgrx::error!(
                    "hash partitioning by type {} is not allowed in transactions: its values hash to \
                     different partitions on each node",
                    crate::cstring(pg_sys::format_type_be(t))
                );
            }
        }
    }
    pg_sys::systable_endscan(scan);
    pg_sys::table_close(rel, pg_sys::AccessShareLock as pg_sys::LOCKMODE);
}
