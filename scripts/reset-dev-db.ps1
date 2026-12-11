# Recreate the local dev database (default: glean).
#
# Use this when the dev DB was migrated before V6 was rewritten by a rebase and
# Flyway reports: Migration checksum mismatch for migration version 6.
# The disposable test DB does not need this script: TestDataSourceConfig creates
# a fresh glean_task_test_<random> database per JVM (#74).
param(
    [string]$Container = "glean-postgres",
    [string]$Database = "glean",
    [switch]$Force
)

$ErrorActionPreference = "Stop"

if (-not $Force) {
    $answer = Read-Host "This will DROP and recreate database '$Database' in container '$Container'. Type YES to continue"
    if ($answer -ne "YES") {
        Write-Host "Cancelled."
        exit 0
    }
}

docker exec $Container psql -U glean -d postgres -c "DROP DATABASE IF EXISTS $Database WITH (FORCE);"
if ($LASTEXITCODE -ne 0) { throw "DROP DATABASE failed" }

docker exec $Container psql -U glean -d postgres -c "CREATE DATABASE $Database;"
if ($LASTEXITCODE -ne 0) { throw "CREATE DATABASE failed" }

Write-Host "Recreated $Database. Flyway will migrate to the latest version on next start."
