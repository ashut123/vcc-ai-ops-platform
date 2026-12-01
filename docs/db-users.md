# DB users & privileges — read-only access plan

Phase 0 deliverable. **Nothing here has been executed** — this is SQL for you to run.

## 1. What exists today

`SHOW GRANTS` reveals (at least) two distinct `vcc` accounts, and which one you get depends
on the host you connect from:

| Account | Reached by | Global privileges | On `vcc.*` |
|---|---|---|---|
| `vcc@192.168.1.91` | `jdbc:...//192.168.1.91:3306` | **`SUPER`** | `ALL PRIVILEGES` |
| `vcc@%` | `jdbc:...//localhost:3306` | `USAGE` | `ALL PRIVILEGES` |

Both share the same password hash (`vcc`/`vcc`, committed in plaintext). `mysql.user` is not
readable by either, so there may be more accounts. `vcc@%` is the **definer of the
`generate_vcc_dummy_data` / `SP_PREPARE_VCC_DUMP_DATA` procedures**.

The MariaDB server is **local to this host** (`mysql -h 127.0.0.1` works and reports
`vcc@localhost`), so `192.168.1.91` and `localhost` are the same server reached two ways —
but they resolve to *different accounts with different privileges*. That's a live footgun:
`vcc-action-tool` is configured for `localhost` while everything else uses `192.168.1.91`.

## 2. Create the read-only user

MariaDB 10.3.39 syntax. **Pick a real password** — don't reuse `vcc`.

```sql
-- Create the account for both host patterns the services actually use.
-- Two rows, because localhost and 192.168.1.91 are matched by different account entries.
CREATE USER IF NOT EXISTS 'vcc_ro'@'localhost'      IDENTIFIED BY 'CHANGE_ME_STRONG';
CREATE USER IF NOT EXISTS 'vcc_ro'@'192.168.1.91'   IDENTIFIED BY 'CHANGE_ME_STRONG';

-- Read-only on the application schema. This is the whole point: it makes the
-- application-level SELECT guard in VccDatabaseTools.executeGuardedSelect a second
-- line of defence rather than the only one.
GRANT SELECT ON `vcc`.* TO 'vcc_ro'@'localhost';
GRANT SELECT ON `vcc`.* TO 'vcc_ro'@'192.168.1.91';

-- REQUIRED for the existing "Database Health" tile — see §4. Global-only privilege;
-- it cannot be scoped to one schema.
GRANT PROCESS ON *.* TO 'vcc_ro'@'localhost';
GRANT PROCESS ON *.* TO 'vcc_ro'@'192.168.1.91';

FLUSH PRIVILEGES;
```

Verify:
```sql
SHOW GRANTS FOR 'vcc_ro'@'192.168.1.91';
-- expect exactly:
--   GRANT PROCESS ON *.* TO ...
--   GRANT SELECT ON `vcc`.* TO ...
```

Then check it actually refuses a write:
```bash
mysql -h 192.168.1.91 -u vcc_ro -p -e \
  "UPDATE vcc_subscription_master_0 SET STATUS='I' WHERE MSISDN='x';" vcc
# expect: ERROR 1142 UPDATE command denied
```

## 3. Which service switches to `vcc_ro`

| Service | Port | DB use today | Change |
|---|---|---|---|
| **`vcc-database-tool`** | 8091 | All `@Tool` methods are `SELECT`; `executeGuardedSelect` blocks DDL/DML at app level | ✅ **Switch to `vcc_ro`.** Highest-value change — this is the service an LLM composes SQL for. |
| **`vcc-mcp-client`** | 8083 | `LiveCallService` (`SELECT COUNT(*)`), `DbMonitorService` (`information_schema.processlist`) | ✅ **Switch to `vcc_ro`** — but see §5, Phase 1 needs write access to two new tables. |
| **`vcc-mcp-server`** | 8090 | **No datasource at all** | ⬜ Nothing to change. Pure MCP aggregator. |
| **`vcc-rag-tool`** | 8092 | **No JDBC** — Ollama vector store only | ⬜ Nothing to change. |
| **`vcc-action-tool`** | 8093 | `UPDATE vcc_subscription_master_<n> SET STATUS` / `SET RATE_PLAN` | ❌ **Keeps write access — must NOT use `vcc_ro`.** But see §6: its current grant is far wider than it needs. |

Config files to edit (2 lines each — username/password):
- [vcc-database-tool/src/main/resources/application.properties:4-5](../vcc-database-tool/src/main/resources/application.properties#L4-L5)
- [vcc-mcp-client/src/main/resources/application.properties:18-19](../vcc-mcp-client/src/main/resources/application.properties#L18-L19)

> Credentials are currently plaintext in files that live in the repo. Switching to `vcc_ro`
> reduces the blast radius of that but doesn't fix it. Worth moving to env vars
> (`${VCC_DB_USER}` / `${VCC_DB_PASSWORD}`) when you touch these lines.

## 4. ⚠️ `PROCESS` is not optional — and it fails silently

`DbMonitorService` polls `information_schema.processlist` every 10s to power the Database
Health tile. **In MySQL/MariaDB, a user without the `PROCESS` privilege sees only its own
threads in that view.**

It does *not* raise an error — the query succeeds and returns a short list. So the tile would
render a confident "no slow queries" while being structurally blind to every other session.
A false negative on a health tile is worse than an outage.

The code at
[DbMonitorService.java:61-64](../vcc-mcp-client/src/main/java/com/telemune/mcp/client/service/DbMonitorService.java#L61-L64)
anticipates this but expects an **exception** (`// e.g. the DB user lacks the PROCESS
privilege`), which is not how the privilege behaves. That catch block won't fire.

This is why the grant above includes `PROCESS`. Note it's a **global** privilege — it cannot
be scoped to `vcc.*`, and it lets `vcc_ro` see query text from all sessions server-wide. That
is a deliberate, small widening of "read-only", and it is the price of that tile.

*(It also explains why the tile works today: `vcc@192.168.1.91` has `SUPER`, which implies
`PROCESS`. Connecting via `localhost` as `vcc@%` — which has only `USAGE` — would already be
silently blind.)*

## 5. Phase 1 will need a writer — plan for it now

CLAUDE.md §4 requires `vcc_portal_metrics(metric, value, ts)` and an `incidents` table,
written by a `@Scheduled` job inside `vcc-mcp-client`. That is incompatible with a
`SELECT`-only account.

Two options:

**(a) Recommended — separate writer account, keep `vcc_ro` genuinely read-only.**
```sql
CREATE USER IF NOT EXISTS 'vcc_portal'@'192.168.1.91' IDENTIFIED BY 'CHANGE_ME_TOO';
GRANT SELECT ON `vcc`.* TO 'vcc_portal'@'192.168.1.91';
GRANT PROCESS ON *.* TO 'vcc_portal'@'192.168.1.91';
-- write scoped to the two portal-owned tables ONLY (grants may be issued
-- before the tables exist; they take effect on creation)
GRANT INSERT, SELECT ON `vcc`.`vcc_portal_metrics` TO 'vcc_portal'@'192.168.1.91';
GRANT INSERT, SELECT, UPDATE ON `vcc`.`incidents`   TO 'vcc_portal'@'192.168.1.91';
FLUSH PRIVILEGES;
```
`vcc-mcp-client` uses `vcc_portal`; `vcc-database-tool` uses `vcc_ro`. The tool-server —
the one taking LLM-composed SQL — then has *no* write path at all, which is the property
worth protecting.

**(b) Simpler — add the two table grants to `vcc_ro`.** One account, but `vcc_ro` is then no
longer literally read-only, and the database tool inherits write ability it shouldn't have.

**Recommendation: (a).** It costs one extra `CREATE USER` and keeps the LLM-facing surface
strictly read-only. Either way, do this *before* Phase 1 so we don't have to migrate mid-phase.

## 6. `vcc-action-tool` — right to keep write, wrong scope (Phase 7)

It needs exactly: `UPDATE` on `vcc_subscription_master_0..9` (`STATUS`, `RATE_PLAN`) and
`SELECT` on `vcc_rate_plan`. It currently holds `ALL PRIVILEGES ON vcc.*` — i.e. `DROP`,
`TRUNCATE`, `DELETE` on all 161 tables. Not urgent (the service is paused), but it belongs in
the Phase 7 guardrail checklist, which already says to assume nothing about it is safe:

```sql
-- Phase 7, not now.
CREATE USER IF NOT EXISTS 'vcc_action'@'192.168.1.91' IDENTIFIED BY 'CHANGE_ME_3';
GRANT SELECT ON `vcc`.* TO 'vcc_action'@'192.168.1.91';
GRANT UPDATE (STATUS, RATE_PLAN) ON `vcc`.`vcc_subscription_master_0` TO 'vcc_action'@'192.168.1.91';
-- ... repeat for _1 .. _9. Column-level UPDATE means it cannot touch MSISDN or EXPIRY_DATE.
FLUSH PRIVILEGES;
```
Also fix its datasource host: it points at `localhost` (→ `vcc@%`) while every other service
uses `192.168.1.91` (→ `vcc@192.168.1.91`). Same server, different privileges.

## 7. What this does and does not fix

Fixes: an LLM-driven service can no longer `DROP`/`UPDATE` anything, regardless of prompt
injection or a gap in the keyword filter. Removes `SUPER` from the portal's normal path.

Does not fix: plaintext credentials in the repo; the `vcc`/`vcc` account continuing to exist
with `SUPER` (consider rotating that password separately); and it does not make heavy
`SELECT`s safe — a read-only account can still table-scan `vcc_subscription_master` (1.5GB).
Poll-interval discipline (CLAUDE.md §5) still matters.
