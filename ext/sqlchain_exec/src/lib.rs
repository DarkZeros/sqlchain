//! sqlchain_exec: run untrusted account SQL safely and deterministically inside PostgreSQL.
//!
//! `sqlchain_exec.run(role, account_id, search_path, sql, read_only, timeout_ms, max_rows, now_ms)`
//! executes `sql` with the privileges of `role` inside a *security-restricted operation*, the
//! mechanism PostgreSQL itself uses to run index expressions and `REFRESH MATERIALIZED VIEW` as the
//! owner:
//!
//! * `SET ROLE`, `RESET ROLE`, `set_config('role', …)` and `SET SESSION AUTHORIZATION` are
//!   rejected, so the SQL can never get back to the privileges of the session user or of the
//!   calling `SECURITY DEFINER` function;
//! * temporary tables, `LISTEN`, `PREPARE`, `DISCARD` and `WITH HOLD` cursors are rejected;
//! * every setting the SQL changes (`SET …`) is rolled back when it returns;
//! * `COMMIT`/`ROLLBACK` are impossible (SPI runs in an atomic context);
//! * an optional timeout cancels the SQL with `query_canceled`;
//! * a function that belongs to another account runs only if it is `SECURITY DEFINER`. In plain
//!   PostgreSQL, triggers, column defaults, views, policies and functions of another role run
//!   with the privileges of whoever uses them, so one account could make another run its code
//!   as that account ("trojan horse"). Here such code can only ever act as its owner.
//! * `caller()` tells a `SECURITY DEFINER` function which account's code called it: the signer
//!   when the transaction's own SQL did, the owner of the calling function otherwise. Unlike the
//!   signer (`sandbox_account()`), it cannot be borrowed: an account whose function the signer
//!   calls cannot call a third account's functions in the signer's name.
//!
//! For consensus, every node must compute the same result from the same transaction:
//!
//! * settings that change results (time zone, date style, float output, …) are fixed;
//! * `now()`, `CURRENT_TIMESTAMP`, `'now'::timestamptz` and `statement_timestamp()` return
//!   `now_ms`, the timestamp recorded in the transaction log;
//! * when `read_only` is false, a parse-analysis hook rejects values that differ between nodes:
//!   system columns (`xmin`, `ctid`, …), OID, xid and LSN typed values (also inside domains,
//!   arrays, ranges and composite types) and stored expressions, `session_user` and
//!   `current_catalog`, collations other than C, POSIX and the builtin provider's, and `EXPLAIN`.
//!   Volatile functions (`random()`, `clock_timestamp()`, …), floating-point maths from the
//!   machine's maths library, and the hashes and binary forms of values that hold OIDs are
//!   revoked in SQL;
//! * the same rules apply to the expressions that DDL stores or evaluates: defaults, constraints,
//!   index expressions, policies, `ALTER … USING`, partition bounds, … (`ddl.rs`); hash partition
//!   keys may not hold enums.
//!
//! On error the error propagates. The caller is expected to run `run()` inside a subtransaction
//! (a PL/pgSQL `BEGIN … EXCEPTION` block): aborting it restores the user id, the security context
//! and the settings, exactly as PostgreSQL does for any other error.
//!
//! The extension also verifies the chain's signatures: secp256k1 ECDSA (`k1.rs`).

use pgrx::prelude::*;
use pgrx::pg_sys::ffi; // `#[pg_guard]` on extern blocks expands to `crate::ffi::pg_guard_ffi_boundary`
use pgrx::{pg_guard, pg_sys, JsonB, PgLogLevel};
use serde_json::{json, Value};
use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};

mod ddl;
mod k1;
mod row_bytes;
mod set_hash;

::pgrx::pg_module_magic!();

/// `STATEMENT_TIMEOUT` in `enum TimeoutId` (src/include/utils/timeout.h, PostgreSQL 18).
const STATEMENT_TIMEOUT: u32 = 3;

/// Microseconds between the Unix epoch and the PostgreSQL epoch (2000-01-01).
const PG_EPOCH_OFFSET_MS: i64 = 946_684_800_000;

/// Settings fixed while account SQL runs, so that every node formats, parses and orders values
/// the same way. The SQL may still change them; the change is rolled back afterwards.
const FIXED_SETTINGS: &[(&str, &str)] = &[
    ("TimeZone", "UTC"),
    ("DateStyle", "ISO, MDY"),
    ("IntervalStyle", "postgres"),
    ("extra_float_digits", "1"),
    ("bytea_output", "hex"),
    ("lc_monetary", "C"),
    ("lc_numeric", "C"),
    ("lc_time", "C"),
    ("default_text_search_config", "pg_catalog.english"),
    ("standard_conforming_strings", "on"),
    ("transform_null_equals", "off"),
    ("array_nulls", "on"),
    ("xmloption", "content"),
    ("synchronize_seqscans", "off"),
    ("gin_fuzzy_search_limit", "0"),
    ("default_toast_compression", "pglz"),
    ("default_table_access_method", "heap"),
    ("default_tablespace", ""),
    ("check_function_bodies", "on"),
    ("row_security", "on"),
    ("max_parallel_workers_per_gather", "0"),
    ("jit", "off"),
    ("statement_timeout", "0"),
    ("lock_timeout", "0"),
    ("idle_in_transaction_session_timeout", "0"),
];

/// Account id of the SQL currently running in the sandbox (`i64::MIN` = none).
static SANDBOX_ACCOUNT: AtomicI64 = AtomicI64::new(i64::MIN);
/// True while state-changing account SQL runs: the determinism guard is active.
static DETERMINISTIC: AtomicBool = AtomicBool::new(false);

thread_local! {
    /// While account SQL runs: the role that `run()` runs it as, then the user that each function
    /// running through `fmgr_security_definer` (SECURITY DEFINER functions, functions with SET
    /// clauses, and account functions, see `needs_owner_check`) runs as, innermost last.
    static FRAMES: std::cell::RefCell<Vec<pg_sys::Oid>> = const { std::cell::RefCell::new(Vec::new()) };
}
static mut PREV_POST_PARSE_ANALYZE_HOOK: pg_sys::post_parse_analyze_hook_type = None;
static mut PREV_NEEDS_FMGR_HOOK: pg_sys::needs_fmgr_hook_type = None;
static mut PREV_FMGR_HOOK: pg_sys::fmgr_hook_type = None;

#[pg_guard]
unsafe extern "C-unwind" {
    fn enable_timeout_after(id: u32, delay_ms: c_int);
    fn disable_timeout(id: u32, keep_indicator: bool);
}

#[pg_guard]
pub unsafe extern "C-unwind" fn _PG_init() {
    PREV_POST_PARSE_ANALYZE_HOOK = pg_sys::post_parse_analyze_hook;
    pg_sys::post_parse_analyze_hook = Some(determinism_hook);
    PREV_NEEDS_FMGR_HOOK = pg_sys::needs_fmgr_hook;
    pg_sys::needs_fmgr_hook = Some(needs_owner_check);
    PREV_FMGR_HOOK = pg_sys::fmgr_hook;
    pg_sys::fmgr_hook = Some(owner_check);
    ddl::install_hooks();
}

// ---------------------------------------------------------------------------------------------
// Other accounts' code runs as its owner
// ---------------------------------------------------------------------------------------------

/// The owner of an account function that runs with its caller's privileges (not SECURITY
/// DEFINER, owned by a non-superuser); None for chain and built-in functions and for SECURITY
/// DEFINER ones.
unsafe fn invoker_function_owner(fn_oid: pg_sys::Oid) -> Option<pg_sys::Oid> {
    let tup = pg_sys::SearchSysCache1(
        pg_sys::SysCacheIdentifier::PROCOID as c_int,
        pg_sys::Datum::from(fn_oid),
    );
    if tup.is_null() {
        return None;
    }
    let p = pg_sys::heap_tuple_get_struct::<pg_sys::FormData_pg_proc>(tup);
    let (owner, secdef) = ((*p).proowner, (*p).prosecdef);
    pg_sys::ReleaseSysCache(tup);
    if secdef || pg_sys::superuser_arg(owner) {
        None
    } else {
        Some(owner)
    }
}

/// `needs_fmgr_hook`: inside the sandbox, calls of account functions go through `owner_check`.
/// (PostgreSQL then also stops inlining those SQL functions, so none escapes the check.)
#[pg_guard]
unsafe extern "C-unwind" fn needs_owner_check(fn_oid: pg_sys::Oid) -> bool {
    if let Some(prev) = PREV_NEEDS_FMGR_HOOK {
        if prev(fn_oid) {
            return true;
        }
    }
    SANDBOX_ACCOUNT.load(Ordering::Relaxed) != i64::MIN && invoker_function_owner(fn_oid).is_some()
}

/// `fmgr_hook`: refuse to start an account function that is not SECURITY DEFINER unless its
/// owner is the current user (inside a SECURITY DEFINER function, its owner).
#[pg_guard]
unsafe extern "C-unwind" fn owner_check(
    event: pg_sys::FmgrHookEventType::Type,
    flinfo: *mut pg_sys::FmgrInfo,
    arg: *mut pg_sys::Datum,
) {
    if let Some(prev) = PREV_FMGR_HOOK {
        prev(event, flinfo, arg);
    }
    if SANDBOX_ACCOUNT.load(Ordering::Relaxed) == i64::MIN {
        return;
    }
    // FHET_END, or FHET_ABORT while an error unwinds, follows each FHET_START that did not fail:
    // FHET_START comes after PostgreSQL has switched to the function's user, outside the PG_TRY
    // that sends FHET_ABORT.
    if event != pg_sys::FmgrHookEventType::FHET_START {
        FRAMES.with(|f| f.borrow_mut().pop());
        return;
    }
    let fn_oid = (*flinfo).fn_oid;
    if let Some(owner) = invoker_function_owner(fn_oid) {
        if owner != pg_sys::GetUserId() {
            let name = cstring(pg_sys::get_func_name(fn_oid));
            let schema = cstring(pg_sys::get_namespace_name(pg_sys::get_func_namespace(fn_oid)));
            error!(
                "function {schema}.{name} belongs to another account and is not SECURITY DEFINER: \
                 it would run with your privileges"
            );
        }
    }
    let user = pg_sys::GetUserId();
    FRAMES.with(|f| f.borrow_mut().push(user));
}

/// The account of role `role_<id>`; None for any other role (superusers, `anonymous`).
unsafe fn role_account(role: pg_sys::Oid) -> Option<i64> {
    let name = pg_sys::GetUserNameFromId(role, true);
    if name.is_null() {
        return None;
    }
    let name = cstring(name);
    let id = name.strip_prefix("role_")?;
    if id.is_empty() || id.len() > 18 || id.starts_with('0') || !id.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    id.parse().ok()
}

/// The account whose code called the account code that is running (see `caller()`).
///
/// The frames are the users the sandbox's SQL ran as, outermost first: `run()`'s role, then one
/// per function call that went through `fmgr_security_definer`. Leaving out the chain's own
/// functions on top (`sqlchain.caller()` itself is a superuser's SECURITY DEFINER function), the
/// running code is that of the last frame's user; its caller is the nearest frame below with
/// another user, or the signer when there is none (the transaction's own SQL is running). None
/// when that frame is not an account's (a chain function, or `anonymous` for free reads), and
/// inside foreign key checks and actions: PostgreSQL runs them as the owner of a table without
/// calling a function, so the frames cannot tell who started them.
unsafe fn current_caller() -> Option<i64> {
    if SANDBOX_ACCOUNT.load(Ordering::Relaxed) == i64::MIN {
        return None;
    }
    let mut user = pg_sys::InvalidOid;
    let mut context: c_int = 0;
    pg_sys::GetUserIdAndSecContext(&mut user, &mut context);
    if context & pg_sys::SECURITY_NOFORCE_RLS as c_int != 0 {
        return None;
    }
    FRAMES.with(|f| {
        let frames = f.borrow();
        if frames.last() != Some(&user) {
            return None; // not where the frames say: unknown
        }
        let mut top = frames.len();
        while top > 1 && pg_sys::superuser_arg(frames[top - 1]) {
            top -= 1;
        }
        let running = frames[top - 1];
        match frames[..top].iter().rposition(|u| *u != running) {
            None | Some(0) => sandbox_account(),
            Some(i) => role_account(frames[i]),
        }
    })
}

// ---------------------------------------------------------------------------------------------
// Determinism guard
// ---------------------------------------------------------------------------------------------

/// Types whose values are node-local: object ids, transaction ids, tuple ids, WAL positions.
fn forbidden_type(t: pg_sys::Oid) -> bool {
    [
        pg_sys::OIDOID,
        pg_sys::OIDVECTOROID,
        pg_sys::REGPROCOID,
        pg_sys::REGPROCEDUREOID,
        pg_sys::REGOPEROID,
        pg_sys::REGOPERATOROID,
        pg_sys::REGCLASSOID,
        pg_sys::REGTYPEOID,
        pg_sys::REGCONFIGOID,
        pg_sys::REGDICTIONARYOID,
        pg_sys::REGNAMESPACEOID,
        pg_sys::REGROLEOID,
        pg_sys::REGCOLLATIONOID,
        pg_sys::XIDOID,
        pg_sys::XID8OID,
        pg_sys::CIDOID,
        pg_sys::TIDOID,
        pg_sys::PG_LSNOID,
        pg_sys::TXID_SNAPSHOTOID,
        pg_sys::PG_SNAPSHOTOID,
        // Stored expressions (pg_attrdef.adbin, pg_class.relpartbound…), which name objects by OID.
        pg_sys::PG_NODE_TREEOID,
    ]
    .contains(&t)
}

fn is_sequence_function(f: pg_sys::Oid) -> bool {
    [
        pg_sys::F_NEXTVAL,
        pg_sys::F_CURRVAL,
        pg_sys::F_SETVAL_REGCLASS_INT8,
        pg_sys::F_SETVAL_REGCLASS_INT8_BOOL,
    ]
    .iter()
    .any(|&o| pg_sys::Oid::from(o) == f)
}

/// Types whose hash is node-local: an enum value is the OID of its label, an aclitem holds role
/// OIDs. (Their text forms, the label and role names, are the same on every node.)
unsafe fn hashes_node_local(t: pg_sys::Oid) -> bool {
    t == pg_sys::ACLITEMOID || pg_sys::get_typtype(t) as u8 == b'e'
}

/// Does a value of type `t` hold a value of a type for which `kind` is true: is `t` such a type,
/// or does one hide in it, as the base type of a domain, the element of an array, the subtype of
/// a range or multirange, or an attribute of a composite type?
pub(crate) unsafe fn type_holds(t: pg_sys::Oid, kind: unsafe fn(pg_sys::Oid) -> bool, depth: u32) -> bool {
    if t == pg_sys::InvalidOid {
        return false;
    }
    if depth > 64 {
        return true; // deeper than any type made by hand: refuse rather than follow
    }
    let base = pg_sys::getBaseType(t);
    if kind(base) {
        return true;
    }
    let elem = pg_sys::get_element_type(base);
    if elem != pg_sys::InvalidOid {
        return type_holds(elem, kind, depth + 1);
    }
    match pg_sys::get_typtype(base) as u8 {
        b'r' => type_holds(pg_sys::get_range_subtype(base), kind, depth + 1),
        b'm' => type_holds(pg_sys::get_multirange_range(base), kind, depth + 1),
        b'c' => pgrx::PgTupleDesc::for_composite_type_by_oid(base).is_some_and(|desc| {
            desc.iter().any(|a| !a.attisdropped && type_holds(a.atttypid, kind, depth + 1))
        }),
        _ => false,
    }
}

/// Can a value of type `t` hold node-local values (`forbidden_type`)?
unsafe fn holds_node_local(t: pg_sys::Oid) -> bool {
    type_holds(t, forbidden_type, 0)
}

/// Does the hash of a value of type `t` depend on the node (`hashes_node_local`)?
pub(crate) unsafe fn hash_is_node_local(t: pg_sys::Oid) -> bool {
    type_holds(t, hashes_node_local, 0)
}

/// `sqlchain_exec.holds_node_local(type)`, for the DDL guard: columns of such a type are refused,
/// since a value can reach a column without a statement of that type (a column default, a cast
/// in `ALTER … USING`, a PL/pgSQL assignment).
#[pg_extern(stable, parallel_safe, name = "holds_node_local")]
fn holds_node_local_sql(t: pg_sys::Oid) -> bool {
    unsafe { holds_node_local(t) }
}

unsafe fn check_type(t: pg_sys::Oid) {
    if holds_node_local(t) {
        let name = cstring(pg_sys::format_type_be(pg_sys::getBaseType(t)));
        error!(
            "values of type {} are not allowed in transactions: they differ between nodes",
            name
        );
    }
}

/// Are the determinism rules in force: state-changing account SQL is running, and the current
/// user is not a superuser (chain functions, owned by one, are trusted when account SQL calls them).
pub(crate) unsafe fn guard_active() -> bool {
    DETERMINISTIC.load(Ordering::Relaxed) && !pg_sys::superuser()
}

#[pg_guard]
pub(crate) unsafe extern "C-unwind" fn determinism_walker(node: *mut pg_sys::Node, ctx: *mut c_void) -> bool {
    use pg_sys::NodeTag::*;
    if node.is_null() {
        return false;
    }
    match (*node).type_ {
        T_Query => {
            let q = node as *mut pg_sys::Query;
            let u = (*q).utilityStmt;
            if !u.is_null() {
                // Utility statements that carry an analysed query or expression.
                let inner = match (*u).type_ {
                    T_CreateTableAsStmt => (*(u as *mut pg_sys::CreateTableAsStmt)).query,
                    T_DeclareCursorStmt => (*(u as *mut pg_sys::DeclareCursorStmt)).query,
                    T_CallStmt => (*(u as *mut pg_sys::CallStmt)).funcexpr.cast(),
                    // Plans and their costs follow each node's table statistics.
                    T_ExplainStmt => error!("EXPLAIN is not allowed in transactions: plans differ between nodes"),
                    _ => std::ptr::null_mut(),
                };
                if determinism_walker(inner, ctx) {
                    return true;
                }
            }
            return pg_sys::query_tree_walker_impl(q, Some(determinism_walker), ctx, 0);
        }
        T_Var => {
            let v = node as *mut pg_sys::Var;
            if (*v).varattno < 0 {
                error!("system columns (ctid, xmin, xmax, cmin, cmax, tableoid) are not allowed in transactions: they differ between nodes");
            }
            if (*v).varattno == 0 {
                // A whole-row reference to a system catalog would expose its OID columns.
                let rel = pg_sys::get_typ_typrelid((*v).vartype);
                if rel != pg_sys::InvalidOid
                    && pg_sys::get_rel_namespace(rel) == pg_sys::Oid::from(pg_sys::PG_CATALOG_NAMESPACE)
                {
                    error!("whole-row references to system catalogs are not allowed in transactions");
                }
            } else {
                check_type((*v).vartype);
                ddl::check_collation((*v).varcollid);
            }
        }
        T_SQLValueFunction => {
            let f = node as *mut pg_sys::SQLValueFunction;
            if (*f).op == pg_sys::SQLValueFunctionOp::SVFOP_SESSION_USER
                || (*f).op == pg_sys::SQLValueFunctionOp::SVFOP_CURRENT_CATALOG
            {
                error!("session_user and current_catalog are not allowed in transactions: they differ between nodes");
            }
        }
        T_FuncExpr if is_sequence_function((*(node as *mut pg_sys::FuncExpr)).funcid) => {
            // nextval('seq') and friends take the sequence as a regclass literal: the name is the
            // same on every node, only the OID differs, and the OID is never returned. Check the
            // other arguments as usual.
            let args = pgrx::PgList::<pg_sys::Node>::from_pg((*(node as *mut pg_sys::FuncExpr)).args);
            for arg in args.iter_ptr() {
                let is_regclass_const = (*arg).type_ == T_Const
                    && (*(arg as *mut pg_sys::Const)).consttype == pg_sys::REGCLASSOID;
                if !is_regclass_const && determinism_walker(arg, ctx) {
                    return true;
                }
            }
            return false;
        }
        T_Const | T_Param | T_FuncExpr | T_OpExpr | T_DistinctExpr | T_NullIfExpr
        | T_ScalarArrayOpExpr | T_RelabelType | T_CoerceViaIO | T_ArrayCoerceExpr
        | T_ConvertRowtypeExpr | T_Aggref | T_WindowFunc | T_SubscriptingRef | T_CaseExpr
        | T_CoalesceExpr | T_MinMaxExpr | T_ArrayExpr | T_FieldSelect | T_CoerceToDomain
        | T_CollateExpr | T_CaseTestExpr | T_CoerceToDomainValue | T_SetToDefault => {
            check_type(pg_sys::exprType(node));
            // The collation it produces (a COLLATE clause, a column's, a domain's) and the one
            // it compares with.
            ddl::check_collation(pg_sys::exprCollation(node));
            ddl::check_collation(pg_sys::exprInputCollation(node));
        }
        _ => {}
    }
    pg_sys::expression_tree_walker_impl(node, Some(determinism_walker), ctx)
}

#[pg_guard]
unsafe extern "C-unwind" fn determinism_hook(
    pstate: *mut pg_sys::ParseState,
    query: *mut pg_sys::Query,
    jstate: *mut pg_sys::JumbleState,
) {
    if let Some(prev) = PREV_POST_PARSE_ANALYZE_HOOK {
        prev(pstate, query, jstate);
    }
    if guard_active() {
        determinism_walker(query as *mut pg_sys::Node, std::ptr::null_mut());
    }
}

// ---------------------------------------------------------------------------------------------
// Execution
// ---------------------------------------------------------------------------------------------

/// Change a setting for the current GUC nest level only (`AtEOXact_GUC` reverts it).
/// `transaction_read_only` refuses `GUC_ACTION_SAVE`, so it is set with `GUC_ACTION_LOCAL`,
/// which is also stacked at the current nest level.
unsafe fn set_guc(name: &str, value: &str, action: pg_sys::GucAction::Type) {
    let n = CString::new(name).expect("setting name");
    let v = CString::new(value).unwrap_or_else(|_| error!("setting value contains a NUL byte"));
    pg_sys::set_config_option(
        n.as_ptr(),
        v.as_ptr(),
        pg_sys::GucContext::PGC_USERSET,
        pg_sys::GucSource::PGC_S_SESSION,
        action,
        true,
        PgLogLevel::ERROR as c_int,
        false,
    );
}

pub(crate) unsafe fn cstring(p: *const c_char) -> String {
    if p.is_null() {
        String::new()
    } else {
        CStr::from_ptr(p).to_string_lossy().into_owned()
    }
}

/// Convert one value (text output form) to JSON, keeping numbers, booleans and JSON typed.
unsafe fn value_to_json(typ: pg_sys::Oid, v: *const c_char) -> Value {
    if v.is_null() {
        return Value::Null;
    }
    let s = cstring(v);
    if typ == pg_sys::BOOLOID {
        Value::Bool(s == "t")
    } else if typ == pg_sys::INT2OID || typ == pg_sys::INT4OID || typ == pg_sys::INT8OID {
        s.parse::<i64>().map(Value::from).unwrap_or(Value::String(s))
    } else if typ == pg_sys::FLOAT4OID || typ == pg_sys::FLOAT8OID {
        match s.parse::<f64>().ok().and_then(serde_json::Number::from_f64) {
            Some(n) => Value::Number(n),
            None => Value::String(s), // NaN, Infinity
        }
    } else if typ == pg_sys::JSONOID || typ == pg_sys::JSONBOID {
        serde_json::from_str(&s).unwrap_or(Value::String(s))
    } else {
        Value::String(s) // numeric, text, bytea ("\x…"), timestamps, …
    }
}

/// Run `sql` through SPI and return the last statement's result as JSON.
unsafe fn execute(sql: &CStr, tcount: i64, max_rows: u64) -> Value {
    if pg_sys::SPI_connect() != pg_sys::SPI_OK_CONNECT as c_int {
        error!("sqlchain_exec: SPI_connect failed");
    }
    let ret = pg_sys::SPI_execute(sql.as_ptr(), false, tcount);
    if ret == pg_sys::SPI_ERROR_TRANSACTION {
        error!("transaction control statements (COMMIT, ROLLBACK, …) are not allowed");
    } else if ret == pg_sys::SPI_ERROR_COPY {
        error!("COPY to or from the client is not allowed");
    } else if ret < 0 {
        error!("sqlchain_exec: SPI_execute failed with code {}", ret);
    }
    let processed: u64 = pg_sys::SPI_processed;
    let tuptable = pg_sys::SPI_tuptable;
    let mut columns = Vec::new();
    let mut rows = Vec::new();
    let mut returned: u64 = 0;
    if !tuptable.is_null() {
        let tupdesc = (*tuptable).tupdesc;
        let natts = (*tupdesc).natts;
        for c in 1..=natts {
            columns.push(Value::String(cstring(pg_sys::SPI_fname(tupdesc, c))));
        }
        returned = processed.min(max_rows);
        for i in 0..returned {
            let tuple = *(*tuptable).vals.add(i as usize);
            let mut row = Vec::with_capacity(natts as usize);
            for c in 1..=natts {
                let typ = pg_sys::SPI_gettypeid(tupdesc, c);
                row.push(value_to_json(typ, pg_sys::SPI_getvalue(tuple, tupdesc, c)));
            }
            rows.push(Value::Array(row));
        }
    }
    pg_sys::SPI_finish();
    json!({
        "columns": columns,
        "rows": rows,
        "rows_affected": processed,
        "truncated": processed > returned && !tuptable.is_null(),
    })
}

/// Execute untrusted SQL as `role` (see the module documentation).
///
/// * `account_id`: the signer, returned by `sandbox_account()` while the SQL runs.
/// * `search_path`: search path while the SQL runs (normally the account's own schema).
/// * `read_only`: run with `transaction_read_only = on` (paid queries, free reads); the
///   determinism guard is only active when this is false.
/// * `timeout_ms`: cancel after this many milliseconds (0 = no limit).
/// * `max_rows`: at most this many result rows are returned (and, for read-only SQL, fetched).
/// * `now_ms`: Unix time in milliseconds returned by `now()` and friends (0 = real time).
#[pg_extern]
#[allow(clippy::too_many_arguments)]
fn run(
    role: pg_sys::Oid,
    account_id: Option<i64>,
    search_path: &str,
    sql: &str,
    read_only: bool,
    timeout_ms: i32,
    max_rows: i64,
    now_ms: i64,
) -> JsonB {
    unsafe {
        if !pg_sys::superuser() {
            error!("sqlchain_exec.run may only be called by superuser-owned chain functions");
        }
        if pg_sys::superuser_arg(role) {
            error!("sqlchain_exec.run refuses to run SQL as a superuser role");
        }
        if pg_sys::InSecurityRestrictedOperation() || SANDBOX_ACCOUNT.load(Ordering::Relaxed) != i64::MIN
        {
            error!("sqlchain_exec.run cannot be nested inside account SQL");
        }
        let csql = CString::new(sql).unwrap_or_else(|_| error!("SQL contains a NUL byte"));
        let max_rows = max_rows.max(0) as u64;
        let tcount = if read_only { max_rows as i64 + 1 } else { 0 };

        let mut save_userid = pg_sys::InvalidOid;
        let mut save_sec_context: c_int = 0;
        pg_sys::GetUserIdAndSecContext(&mut save_userid, &mut save_sec_context);
        let save_xact_ts = pg_sys::GetCurrentTransactionStartTimestamp();
        let save_stmt_ts = pg_sys::GetCurrentStatementStartTimestamp();

        let nest_level = pg_sys::NewGUCNestLevel();
        for (name, value) in FIXED_SETTINGS {
            set_guc(name, value, pg_sys::GucAction::GUC_ACTION_SAVE);
        }
        set_guc("search_path", search_path, pg_sys::GucAction::GUC_ACTION_SAVE);
        if read_only {
            set_guc("transaction_read_only", "on", pg_sys::GucAction::GUC_ACTION_LOCAL);
        }
        if now_ms > 0 {
            set_start_timestamps((now_ms - PG_EPOCH_OFFSET_MS) * 1000, (now_ms - PG_EPOCH_OFFSET_MS) * 1000);
        }
        SANDBOX_ACCOUNT.store(account_id.unwrap_or(i64::MIN + 1), Ordering::Relaxed);
        DETERMINISTIC.store(!read_only, Ordering::Relaxed);
        FRAMES.with(|f| {
            let mut f = f.borrow_mut();
            f.clear();
            f.push(role);
        });
        pg_sys::SetUserIdAndSecContext(
            role,
            save_sec_context
                | (pg_sys::SECURITY_LOCAL_USERID_CHANGE | pg_sys::SECURITY_RESTRICTED_OPERATION)
                    as c_int,
        );

        // currval() and lastval() read per-session state, and every node runs transactions in
        // different sessions: each transaction starts without any, and leaves none behind.
        ResetSequenceCaches();
        if timeout_ms > 0 {
            enable_timeout_after(STATEMENT_TIMEOUT, timeout_ms);
        }
        let csql_ref: &CStr = &csql;
        let result = PgTryBuilder::new(|| execute(csql_ref, tcount, max_rows))
            .finally(|| {
                if timeout_ms > 0 {
                    disable_timeout(STATEMENT_TIMEOUT, false);
                }
                SANDBOX_ACCOUNT.store(i64::MIN, Ordering::Relaxed);
                DETERMINISTIC.store(false, Ordering::Relaxed);
                FRAMES.with(|f| f.borrow_mut().clear());
                ResetSequenceCaches();
                if now_ms > 0 {
                    set_start_timestamps(save_xact_ts, save_stmt_ts);
                }
            })
            .execute();

        pg_sys::AtEOXact_GUC(false, nest_level);
        pg_sys::SetUserIdAndSecContext(save_userid, save_sec_context);
        JsonB(result)
    }
}

// commands/sequence.h, not in pgrx's bindings: what DISCARD SEQUENCES does. It forgets this
// session's currval()/lastval() state and cannot raise an error.
extern "C-unwind" {
    fn ResetSequenceCaches();
}

/// Override the transaction and statement start timestamps (what `now()` returns).
/// `SetParallelStartTimestamps` is how parallel workers inherit the leader's timestamps; it
/// asserts that it runs in a parallel worker, so pretend to be one for the duration of the call.
unsafe fn set_start_timestamps(xact_ts: pg_sys::TimestampTz, stmt_ts: pg_sys::TimestampTz) {
    let save = pg_sys::ParallelWorkerNumber;
    pg_sys::ParallelWorkerNumber = 0;
    pg_sys::SetParallelStartTimestamps(xact_ts, stmt_ts);
    pg_sys::ParallelWorkerNumber = save;
}

/// True while account SQL is running (inside a security-restricted operation). Chain entry
/// points call this to refuse being invoked from inside a transaction's own SQL.
#[pg_extern]
fn in_sandbox() -> bool {
    unsafe { pg_sys::InSecurityRestrictedOperation() }
}

/// The account whose code called the running account code: the signer when the transaction's
/// own SQL did (directly, or through the signer's own functions), the owner of the calling
/// function when another account's function did. NULL outside the sandbox, for free reads, when
/// a chain function called, and inside foreign key checks and actions. `sqlchain.caller()`.
#[pg_extern]
fn caller() -> Option<i64> {
    unsafe { current_caller() }
}

/// The account whose transaction is running, or NULL outside the sandbox (and for free reads).
#[pg_extern]
fn sandbox_account() -> Option<i64> {
    let v = SANDBOX_ACCOUNT.load(Ordering::Relaxed);
    if v == i64::MIN || v == i64::MIN + 1 {
        None
    } else {
        Some(v)
    }
}
