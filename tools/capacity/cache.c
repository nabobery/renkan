#include <sqlite3ext.h>
SQLITE_EXTENSION_INIT1

static void cache_bytes(sqlite3_context *context, int argc, sqlite3_value **argv) {
    (void)argc;
    (void)argv;
    int current, highwater;
    sqlite3 *db = sqlite3_context_db_handle(context);
    int rc = sqlite3_db_status(db, SQLITE_DBSTATUS_CACHE_USED, &current, &highwater, 0);
    if (rc == SQLITE_OK && current >= 0) {
        sqlite3_result_int(context, current);
    } else {
        sqlite3_result_error(context, "SQLite cache usage unavailable", -1);
    }
}

int sqlite3_extension_init(sqlite3 *db, char **error, const sqlite3_api_routines *api) {
    (void)error;
    SQLITE_EXTENSION_INIT2(api);
    return sqlite3_create_function(db, "renkan_cache_bytes", 0, SQLITE_UTF8 | SQLITE_DIRECTONLY,
                                   0, cache_bytes, 0, 0);
}
