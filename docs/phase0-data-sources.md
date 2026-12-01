# Phase 0 — DB Schema & Data-Source Audit

**Audited:** 2026-07-27 · **Target:** `192.168.1.91:3306/vcc` · **Method:** read-only
`information_schema` + bounded `SELECT`s. No writes, no DDL.

> Scope note: this documents *what the data actually is*, not what the pipeline is
> designed to produce. Where the two disagree, the measured value is recorded and the
> conflict is called out.

---

## 0. Headline findings (read these before planning Phase 1)

| # | Finding | Impact |
|---|---|---|
| **F1** | **Server is MariaDB 10.3.39, not MySQL.** | `@@transaction_isolation` and other MySQL-8 vars don't exist. Affects any version-sensitive SQL. |
| **F2** | **The `_0`–`_9` shards are the clean, authoritative subscriber set (3,510,895 rows, 100% referentially valid). `vcc_subscription_master` is the same data plus ~10.35M generated dummy rows.** Proven arithmetically to a 174-row residual. | **CLAUDE.md §2/§5 are CORRECT — keep querying the shards.** An earlier draft of this document said the opposite; that was wrong and is retracted. See §3. |
| **F3** | **No table in this database carries live production traffic, and the bulk of the subscriber data is machine-generated.** Newest timestamp anywhere = `2026-07-20`; most report tables stop in 2020–21; stored procedures named `generate_vcc_dummy_data` / `generate_0001_subscribers` / `SP_PREPARE_VCC_DUMP_DATA` exist and their run times line up with the data. | Phases 3–5 have no live source to trend. See §3.1 and §5. |
| **F4** | **`vcc_fwd_call_logs` holds 11 rows of synthetic seed data.** | The shipped Calls Per Minute / Total Calls / Live Calls tiles are reading a near-empty test table. See §4. |
| **F5** | **`vcc_mailbox_log_*` and `vcc_retrieval_log` have zero indexes.** | Any time-range query is a full scan × 10 shards. Constrains Phase 1 poll intervals. |
| **F6** | **The `vcc` DB account has `ALL PRIVILEGES` + `SUPER`.** There is no read-only path today. | Phase 0 checklist item 3 is **not satisfied**. See §7. |
| **F7** | **FreeSWITCH ESL :8021 is unreachable** from this host (tested `192.168.1.91`, `127.0.0.1`). | Phase 2 live-call feature is blocked, exactly as CLAUDE.md anticipated. |
| **F8** | **Voicenote (`0100`) is effectively unused** — 2 subscribers in the parent, 0 in the shards. | A "split voicemail/voicenote" tile will render an empty half. |

---

## 1. Server

| Property | Value |
|---|---|
| Version | `10.3.39-MariaDB-log` |
| `@@hostname` | `localhost.localdomain` |
| Schema | `vcc` (only non-system DB) |
| Table count | **161** (matches CLAUDE.md) |
| Engines | Mixed InnoDB / MyISAM — see §6 |
| `@@read_only` | `0` |

---

## 2. `SERVICE_TYPE` — the full code list

Authoritative source is `vcc_rate_plan` (3 rows) / `vcc_rate_plan_new` (4 rows).
Codes are `varchar(4)`, zero-padded, and look like a **bitmask** (`0001`/`0010`/`0100`).

| Code | Service | plan_name | plan_id | Validity | Renew | Subscribers (parent tbl) |
|---|---|---|---|---|---|---|
| `0010` | **Voicemail** (30s) | `basic` | 23 | 7 d | 5 / 3 d | 13,510,275 active |
| `0100` | **Voicenote** (90s) | `défaut` | 25 | 9 d | 4 / 12 d | **2 active** |
| `0001` | **MCA** | `basic_mca` | 26 | 30 d | 3 / 30 d | 349,980 active · 20 inactive |
| `0001` | MCA *Try & Buy* | `try_buy` | 27 | — | — | (shares code `0001`) |

**Gotchas:**
- `0000` is the column **default** in `vcc_fwd_call_logs` / `vcc_retrieval_log` — it means
  "unset", not a service. Exclude it.
- `SERVICE_TYPE` is `varchar(20)` in `vcc_notification` but `varchar(4)` everywhere else.
- Two rate plans share code `0001`; **`SERVICE_TYPE` alone cannot distinguish `basic_mca`
  from `try_buy`.** Join on `RATE_PLAN` → `plan_id` for that.
- `vcc_rate_plan` vs `vcc_rate_plan_new` differ structurally: the `_new` table replaces
  `SUB_CODE`/`sub_validity`/`RENEW`/`renew_validity` with encoded
  `SUB_FB_CHG_CODE` strings (e.g. `CC:1,DAYS:30,STID:300;…`). **The DB tool currently reads
  the old table.** Which is authoritative is an open question (§8, Q2).

`STATUS` domain is `A` (active) / `I` (inactive) only — the existing tool's mapping is correct.

---

## 3. Subscriber tables — the sharding is NOT what CLAUDE.md describes

### Shard key: confirmed = **last digit of MSISDN**
`vcc_subscription_master_0` contains only MSISDNs ending `0`; `_7` only `7`. Clean, no bleed.

### Schema: confirmed identical
All 10 shards **and** the unsharded parent share one 8-column schema (verified by MD5
fingerprint over `column_name:type:nullable:key`, all 11 tables identical):

```
MSISDN           varchar(15)  NOT NULL   PRI
SERVICE_TYPE     varchar(4)   NOT NULL   PRI   default ''
EXPIRY_DATE      datetime     NULL             default current_timestamp()
RATE_PLAN        smallint(6)  NULL             default 0
DATE_REGISTERED  datetime     NULL
STATUS           varchar(2)   NULL
SERVICE_FLAG     varchar(10)  NOT NULL   default '0000000000'
LAST_VISIT_TIME  timestamp    NOT NULL   default current_timestamp()
```
Indexes per shard: `PRIMARY(MSISDN, SERVICE_TYPE)`, `VSM_MSDN_ST_STS_IND(MSISDN, SERVICE_TYPE, STATUS)`.
Note there is **no index on `STATUS`, `SERVICE_TYPE`, or `DATE_REGISTERED` alone** — so
"count by service" and "count by status" are full scans.

### Row counts differ — and the difference is generated dummy data

| Measure | Value |
|---|---|
| Sum of `_0`…`_9` | **3,510,895** |
| `vcc_subscription_master` (parent) | **13,860,277** |
| Shard rows found in parent (2,000 sampled) | **2000 / 2000** — shards ⊂ parent |
| Parent rows with MSISDN ending `0` | **1,392,796** vs shard_0's **357,853** |

The parent looked "fresher and more complete", which is what an earlier draft of this
document concluded. **That conclusion was wrong.** Referential integrity settles it:

| | distinct `RATE_PLAN` | range | rows pointing at a real `plan_id` |
|---|---|---|---|
| **Shards `_0`–`_9`** | **2** (23, 26) | 23–26 | **3,510,895 / 3,510,895 = 100%** |
| **Parent** | **50** | **1–50** | 4,459,516 / 13,860,277 = **32%** |

`vcc_rate_plan` only defines `plan_id` 23, 25, 26 (27 in `_new`). A column holding exactly
50 distinct values spanning 1–50, evenly distributed at ~200,900 rows each, is the signature
of `FLOOR(RAND()*50)+1`. The parent also contains MCA (`0001`) subscribers sitting on
`RATE_PLAN` 23 — which is the *voicemail* plan — an internally impossible combination.

### 3.1 Proof: the parent = shards + generator output

`vcc_dump_data` (12.55M rows: `MSISDN, SERVICE_TYPE, LANGUAGE, SUB_TYPE, MAILBOX_TYPE`) is
the staging/load source, and its own profile is self-incriminating — the largest bucket is
**exactly 9,999,999 rows** of `SERVICE_TYPE=0010` with `MAILBOX_TYPE`/`SUB_TYPE` NULL:

```
parent                 =   13,860,277
shards (real)          =    3,510,895
parent - shards        =   10,349,382
dump_data dummy 0010   =    9,999,999   (0010, MAILBOX_TYPE NULL, SUB_TYPE NULL)
dump_data dummy 0001   =      349,209   (0001, MAILBOX_TYPE NULL — matches the 349,209
                                         parent MCA rows on voicemail plan 23, exactly)
dummy total            =   10,349,208
unexplained residual   =          174   (0.001%)
```

**The generator used its own MSISDN prefixes, which separates real from fake cleanly.**
Grouping the parent by `LEFT(MSISDN,4)`:

| prefix | rows | `RATE_PLAN` range | distinct | verdict |
|---|---|---|---|---|
| `2210` | **10,000,000** | **1–50** | **50** | ❌ generated — a round ten million, random plans |
| `2217` | 3,510,459 | 23–26 | 2 | ✅ real — matches the shards |
| `2219` | 349,208 | 23 only | 1 | ❌ generated — MCA on the *voicemail* plan |
| `2213` | 434 | 23 | 1 | ✅ real |
| `919…` | ~173 | 26–45 | — | Telemune test numbers (country code 91) |

Real prefixes (`2217` + `2213`) = **3,510,893** vs the shard total **3,510,895** — a
difference of **2 rows**. The shards use only `2217`/`2213`; the 10M dummy batch uses `2210`,
which appears in **no shard at all**. The ~173 `91…` rows are exactly the residual left over
from the arithmetic above.

**Independent confirmation from a different table.** `vcc_auth_user` holds mailbox
credentials — one row per provisioned subscriber, so it must scale with the real subscriber
base:

| | rows |
|---|---|
| `vcc_auth_user_0`…`_9` (sum) | **3,510,278** |
| `vcc_auth_user` (parent) | **3,160,397** |

Both land at ~3.5M. **Neither is anywhere near 13.86M.** If there were really 13.86M
subscribers, there would have to be ~13.86M mailbox credential rows. There are not — and this
argument is completely independent of the `RATE_PLAN` reasoning.

Corroborating evidence:
- **Stored procedures exist with matching names and dates** (no triggers, no events,
  `event_scheduler=OFF` — so shards are populated by manual procedure runs, not live sync):

  | Procedure | Created | Lines up with |
  |---|---|---|
  | `generate_vcc_dummy_data` | 2026-07-17 12:00:28 | — |
  | `generate_0001_subscribers` | 2026-07-17 12:06:14 | valid-plan max `DATE_REGISTERED` = 2026-07-17 **12:09:11** |
  | `SP_PREPARE_VCC_DUMP_DATA` | 2026-07-20 17:28:54 | dangling-plan max `DATE_REGISTERED` = 2026-07-20 **17:12:51** |

  Bodies are unreadable: the definer is `vcc@%` while we connect as `vcc@192.168.1.91` (a
  different account), and `mysql.proc` is denied. The names, dates and arithmetic are the
  evidence.
- `vcc_mailbox_log` records **3,510,876** `SUBSCRIBED` events — within 19 rows of the shard
  total 3,510,895. The shards and the subscription event log are one consistent set.
- `left_msisdn` (16.6M) and `check_msisdn` (10.2M) are single-column `msisdn` pools — the
  generator's worklist. (Resolves Q3.)

> **Conclusion — CLAUDE.md is right, keep looping the shards.** `vcc_subscription_master_0`
> …`_9` are the internally consistent dataset with valid foreign keys; the parent is that
> same data plus ~10.35M rows of generated filler. `VccDatabaseTools`'s existing
> shard-looping behaviour
> ([VccDatabaseTools.java:27](../vcc-database-tool/src/main/java/com/telemune/tool/database/tools/VccDatabaseTools.java#L27))
> is **correct and needs no change**. Reporting 3,510,895 is the right answer;
> 13,860,277 would be wrong.
>
> Caveat worth stating plainly: "real" here means *internally consistent*, not *production
> traffic*. The shard data was itself bulk-loaded (e.g. `vcc_mailbox_log_0` shows hundreds of
> rows inserted within the same second at `2025-08-19 14:10:07`–`14:10:15`, with sequential
> MSISDNs). Nothing in this instance is live — see F3.

### Companion sharded tables (same `_0`–`_9` pattern, same subset problem)
- `vcc_auth_user` (2.71M parent / ~348k per shard) — mailbox credentials, `WPIN`, `LANGUAGE`,
  `GREETING_TYPE`, `IMSI`. Indexes: `PRIMARY(MSISDN)`, `MSISDN_SERVCIE_COMP(MSISDN, SERVICE_TYPE)`.
- `vcc_mailbox_log` (3.51M parent / ~348k per shard) — see §5.
- Legacy leftovers: `vcc_subscription_master_old` (47), `vcc_auth_user_old` (37),
  `vcc_subscription_master_temp` (0), `vcc_auth_user_temp` (0).

---

## 4. Call / recording tables

### `vcc_fwd_call_logs` — the table every current call tile reads
**11 rows.** Created `2025-11-17`. All rows dated `2026-07-21 12:59–13:11`.

```
SERVER_ID, CALL_ID, ORIGINATING_NUMBER (A), DESTINATION_NUMBER (B), CIRCUIT_ID,
IAM_CAUSE_CODE, REL_CAUSE_CODE, MSG_LENGTH, VOICE_MSG_INDEX, CALL_TIME,
CALL_DURATION, ANSWERED, SERVICE_TYPE, SUB_TYPE, RATE_PLAN, FILENAME, ORG_CNT_CODE
```
Index: `idx_vfwdclog(CALL_TIME, SERVICE_TYPE, SUB_TYPE, RATE_PLAN)` — good; the existing
`CALL_TIME >= NOW() - INTERVAL 1 MINUTE` poll is index-served and cheap.

**The 11 rows are synthetic.** Evidence: MSISDNs run sequentially (`…0761`→`…0770`),
timestamps are evenly spaced ~75s apart, `FILENAME` is stamped `250821…` (2025-08-21) which
contradicts `CALL_TIME` (2026-07-21), `MSG_LENGTH` is `0` on every row, and two rows have
`CALL_DURATION` of 120s and 180s — **both exceed the 30s voicemail cap** for their
`SERVICE_TYPE` `0010`. This is hand-seeded demo data.

Useful domains observed: `REL_CAUSE_CODE` ∈ {`SUBSCRIBER_ABSENT`, `BUSY`, `NO_ANSWER`,
`NORMAL_CLEARING`}; `ANSWERED` ∈ {0,1}. `FILENAME` is the recording handle
(`yyMMddHHmmss` + sequence) — this is the `vcc_recording_war` metadata write described in
CLAUDE.md §1. **`MSG_LENGTH` is the recording-length field and it is never populated**, so
"avg recording duration vs 30s/90s cap" (Phase 3) has no source. Related: `vcc_fwd_call_logs_history` (2), `vcc_fwd_call_logs_load` (0).

### `vcc_retrieval_log` — retrieval / playback
490 rows, newest `2025-05-16`, **no indexes**. Contains one corrupt row (`CALL_TIME` =
`0012-10-15`). Rich per-action counters (`NO_MSGREAD`, `NO_MSGDEL`, `NO_GREETADD`,
`NO_DIALED`, …) that would map well onto a Phase 3 retrieval funnel — but the data is 14
months stale.

### `vcc_notification` — the MCA/voicemail SMS notification table
31 rows, newest `CALL_TIME` = **2021-07-14**. Has exactly the right columns for Phase 4
delivery tiles (`STATUS` default `N`, `RETRY_COUNT`, `UPDATE_TIME`, `DELIVERY_INTERFACE`,
`RECORD_DURATION`) but is 5 years dead.

---

## 5. Upstream systems — queryable vs needs instrumentation

Verdicts are based on measured row counts and `MAX(timestamp)`. "Stale" means the table
exists with the right shape but has received nothing recently.

| Upstream system | Best source found | Rows | Newest data | Verdict |
|---|---|---|---|---|
| **Subscription (outcome)** | `vcc_mailbox_log_*` | 3.51M | **2026-07-16** | ✅ **Queryable** — freshest real data in the DB |
| **Recording metadata** | `vcc_fwd_call_logs` | **11** | 2026-07-21 | ⚠️ **Schema right, data synthetic** (§4) |
| **Retrieval / playback** | `vcc_retrieval_log` | 490 | 2025-05-16 | ⚠️ **Stale** (14 mo) |
| **Charging** | `chg_response` | 3,763 | 2025-08-21 | ⚠️ **Stale** (11 mo) |
| **HLR** | `vcc_hlr_active` / `vcc_hlr_inactive` | 37 / 186 | 2025-11-03 | ❌ **State snapshot, not an event log** — no per-lookup record |
| **Rule engine** | — | — | — | ❌ **Needs instrumentation** — no table logs the HLR→charging→activate decision |
| **Notifications (SMS out)** | `vcc_notification` | 31 | **2021-07-14** | ❌ **Dead** |
| **SMS gateway (unip)** | `unip_sms_request_mdr` / `unip_sms_response_mdr` / `unip_cdrs` | 923/243/149 | 2025-08-21 | ⚠️ **Stale** |
| **SMS gateway (smsg)** | `smsg_sms_response_mdr` | 170k | 2025-09-23 | ⚠️ **Stale**; contains `0000-00-00` values |
| **USSD** | `vcc_ussd_operation` | **0** | — | ❌ **Needs instrumentation** |
| **Recording storage / disk** | — | — | — | ❌ **No source** — nothing in the DB carries disk stats |
| **FreeSWITCH live state** | ESL :8021 | — | — | ❌ **Unreachable** (F7) |

### The subscription funnel is only partly reconstructable
`vcc_mailbox_log_*` records the **outcome**, not the steps:
- `DESCRIPTION` ∈ {`SUBSCRIBED` (3,510,876), `UNSUBSCRIBED` (43)} — **only terminal states**
- `TYPE` ∈ {`S`ubscribe, `U`nsubscribe}
- `INTERFACE` (the channel) ∈ **`I` = 3,510,876 · `W` = 109** — only two channels present.
  `I` is presumably IVR; **SMS and USSD channels never appear.**
- `UPDATED_BY` = the operator MSISDN for `I`, or a GUI account (`admin/CBCM`,
  `custcare/CBCM`) for `W` — useful for attributing web changes.
- Other domains: `MAILBOX_TYPE` ∈ {`basic`, `basic_mca`, `NA`}, `CDR_STATUS` = `N` always,
  `SUB_TYPE` ∈ {`P`, `-1`}.

> **Phase 4's "request → HLR → charging → subscribed" funnel is NOT queryable as designed.**
> There is no failed-request row and no per-attempt HLR or charging record tied to a
> subscription attempt. Only the successful terminal state is logged. Either Phase 4 narrows
> to "subscribed/unsubscribed counts by channel and service", or the rule engine needs
> instrumentation first.

### Log files
`vcc.logs.dir` in
[application.properties:24](../vcc-mcp-client/src/main/resources/application.properties#L24)
points at `/home/Ashutosh/Development/AiLabs/.test-logs`. That directory holds **4
hand-written fixture files** (5, 2, 3 and 2 lines) with lines like
`ERROR fresh test error to confirm the panel works` and
`FATAL another simulated failure`. Subdirectories `HLR/` and `VCCAdmin/` exist, and one
archive dir (`XMLIVRControllerCallLogArc26_07_2024.d`) is deliberately excluded by the
monitor. These are test fixtures — **the real Expresso path (`/home/vccuser/logs`) has not
been pointed at or validated.** Real log format is therefore still unknown (§8, Q4).

---

## 6. Table inventory notes (161 total)

- **Engine split matters:** `vcc_mailbox_log` (parent), `vcc_recording_report`,
  `vcc_retrival_report`, `vcc_rate_plan` and many report tables are **MyISAM** — table-level
  write locks, and no crash safety. The sharded `_0`–`_9` copies are InnoDB.
- **Largest tables:** `left_msisdn` (16.6M, 618MB), `vcc_subscription_master` (14.25M,
  1.5GB), `vcc_dump_data` (12.55M, 1.68GB), `check_msisdn` (10.18M, 339MB).
  `left_msisdn` / `check_msisdn` / `vcc_dump_data` have **no time column** and look like
  bulk-load staging sets — purpose unconfirmed (§8, Q3).
- **~40 tables are empty (0 rows)**, including several Phase 3/4 targets:
  `mca_call_detail`, `mca_summary_report`, `mca_sms_send_report`, `vcc_ussd_operation`,
  `vcc_service_unsub`, `vcc_provisioning_summary`, `sms_sent`, `sms_request_mdr`.
- **Dev/personal scratch tables present in the same schema** — `rohit`, `rohit_fwd`, `udit`,
  `umang5`, `sanchit_test`, `test`, `empl`, `shipments_deduped`, `users`, `user`.
  Worth excluding from any "table growth" tile so they don't read as real objects.
- Full dump: `tables_by_rows.tsv` in the session scratchpad (name, approx rows, MB, engine,
  create_time).

---

## 7. Safe read path — **checklist item NOT satisfied**

Phase 0 asks to "confirm a staging/dev DB or safe read path so monitoring work never risks live."

Measured: the credentials in
[application.properties:4-5](../vcc-database-tool/src/main/resources/application.properties#L4-L5)
(`vcc`/`vcc`, committed in plaintext, shared by both `vcc-database-tool` and
`vcc-mcp-client`) hold:
```
GRANT SUPER ON *.* TO `vcc`@`192.168.1.91`
GRANT ALL PRIVILEGES ON `vcc`.* TO `vcc`@`192.168.1.91`
```
So the portal connects with a full read-write, `SUPER`-privileged account. The only thing
preventing a destructive statement today is the application-level keyword filter in
`executeGuardedSelect`
([VccDatabaseTools.java:143](../vcc-database-tool/src/main/java/com/telemune/tool/database/tools/VccDatabaseTools.java#L143)).
That filter is reasonable but it is a **single application-layer defence in front of an
account that can drop the schema** — and it is the layer an LLM composes input for.

Mitigating context: §5 establishes this instance carries no live traffic, so it is closer to
a lab copy than production. That is an argument for confirming its status, not for leaving
the grant as-is — especially before Phase 7 turns on mutating tools.

**Recommendation (needs your go-ahead, §8 Q5):** create a `vcc_ro` user with
`GRANT SELECT ON vcc.*` only, and point both services at it. Cheap, reversible, and removes
the whole class of risk for Phases 1–6. This is a one-line grant — but it is a change on a
server I was asked only to inspect, so I have not run it.

---

## 8. Open questions — I need your answers to close Phase 0

**Q1 — RESOLVED, no longer blocking. Which subscriber table is authoritative? → the shards.**
The parent is the shards plus ~10.35M generated rows, proven to a 174-row residual (§3.1).
CLAUDE.md §2/§5 are correct as written and the existing tools need no change. **No action
needed from you** — flagging only because an earlier draft of this document told you the
opposite. That was wrong; disregard it.
*Still worth your confirmation:* is the plan to finish loading the shards from
`vcc_dump_data`, or is the parent-table dummy fill just scratch work that should be dropped?
That affects whether shard row counts will move under us during Phase 1.

**Q2 — `vcc_rate_plan` or `vcc_rate_plan_new`?**
The tools read the old one. `_new` has a 4th plan (`try_buy`) and an encoded charging-code
format. Which should the portal treat as current?

**Q3 — RESOLVED. What are `left_msisdn`, `check_msisdn`, `vcc_dump_data`?**
All three are generator/load scaffolding. `left_msisdn` (16.6M) and `check_msisdn` (10.2M)
are single-column `msisdn` worklist pools. `vcc_dump_data` (12.55M) is the subscriber load
staging table, and is where the 9,999,999-row dummy batch lives (§3.1). **Exclude all three
from any Phase 5 "table growth" tile** — they're scratch, ~2.6GB of it, and their growth
means nothing operationally. Confirm they're safe to ignore (I'm not proposing we drop them).

**Q4 (partially resolved) — Where are the real logs?**
`/home/vccuser` **does exist on this host**, but it is `Permission denied` to your account,
and `/home/vccuser/logs` is therefore unverifiable. `/opt/vcc` and `/var/log/vcc` do not
exist. So either this host isn't the Expresso app server, or we need read access to that
home. What I need: read access (or a copied sample) of one real file per source — VCC app,
HLR, VCCAdmin, XML IVR controller. The current fixtures are 2–5 line hand-written stubs and
tell us nothing about real format, so any parser written now would be guesswork.

**Q5 — RESOLVED (approved). Read-only user.**
SQL and the per-service switch matrix are in [db-users.md](db-users.md). Not executed — it's
yours to run. Two things there need your decision: pick real passwords, and choose option (a)
(separate `vcc_portal` writer, recommended) vs (b) for the Phase 1 metrics tables.
⚠️ The grant **must include `PROCESS`** or the existing Database Health tile silently goes
blind — see [db-users.md §4](db-users.md).

**Q6 — Given F3/F4, what should Phases 3–5 do?**
Most of their sources are stale or empty. Options as I see them: (a) build the tiles against
real schema and let them honestly render "no recent data"; (b) get live traffic flowing into
this instance first; (c) reorder the roadmap to front-load what has real data (subscriptions
via `vcc_mailbox_log`, agent/platform observability from Phase 2, which is self-generated).
**I'd suggest (c) plus (a)** — Phase 2's agent-observability tiles are the only ones whose
data source we create ourselves, so they'll work regardless.

**Q7 — RESOLVED (with a caveat). MCA `service_type` ambiguity.**
The `RATE_PLAN` → `plan_id` join is the right mechanism, but in the shards **no subscriber is
on `try_buy` (plan 27)** — shard MCA rows use plan 26 (`basic_mca`) only. So a "Try & Buy vs
basic MCA" split has no data to show today. In the parent, `0001` rows are 349,209 on plan 23
(voicemail — impossible) and 791 on plan 26, which is further evidence the parent's MCA rows
are generated. Nothing to build against here yet.

---

## 9. Phase 0 checklist status

| Item | Status |
|---|---|
| Document DB schema; full `service_type` list; confirm 10 shards identical; note key tables | ✅ **Done** — §2, §3, §4. Shards confirmed schema-identical **and** confirmed to be the authoritative set (§3.1) |
| For each upstream system, find where it logs; mark queryable / needs instrumentation | ✅ **Done** — §5. 1 queryable, 4 stale, 5 need instrumentation |
| Confirm a staging/dev DB or safe read path | ⚠️ **Partly** — §7. No read-only *account* exists (blocked on Q5), but §3.1 establishes this instance carries **no live traffic**, so read-only work here is low-risk in practice |

**Open questions remaining: Q2, Q4, Q5, Q6** (Q1, Q3, Q7 resolved).
**Blocking Phase 1: Q5 only** (read-only user) — and that is a safety preference, not a
technical blocker.

**Not started (correctly): all Phase 1+ feature code.**

---

## 10. Verified runtime

The stack was brought up and exercised end-to-end on 2026-07-27 — see
[runbook-local.md](runbook-local.md) for commands, ports, and two config gotchas
(`JAVA_HOME` on Java 8; paused tool-servers are safe to leave down).

Confirmed by observing the live socket during a request: `/agent/ask` reaches
**Sarvam at `20.235.220.20:443`** (`api.sarvam.ai`), with **no** traffic to any local Ollama.
The only Ollama reference in `vcc-mcp-client` is a stale comment in `LiveCallService`.
`vcc-rag-tool` is the component that needs Ollama (`192.168.1.211:11434`, unreachable).

---

## 11. The subscriber-count query — audited

### What the tool actually runs
[VccDatabaseTools.java:26-40](../vcc-database-tool/src/main/java/com/telemune/tool/database/tools/VccDatabaseTools.java#L26-L40) —
`TABLE_COUNT = 10`, `TABLE_PREFIX = "vcc_subscription_master_"`:

```java
long total = 0;
for (int i = 0; i < TABLE_COUNT; i++) {          // i = 0..9, all ten
    String table = TABLE_PREFIX + i;             // vcc_subscription_master_0 .. _9
    Long count = jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM " + table, Long.class);
    total += (count != null) ? count : 0;
}
```

### Audit result: the loop is correct
It is **not** hitting a single shard, and it is **not** reading the parent table. Per-shard
counts, verified directly:

| `_0` | `_1` | `_2` | `_3` | `_4` | `_5` | `_6` | `_7` | `_8` | `_9` | sum |
|---|---|---|---|---|---|---|---|---|---|---|
| 357,853 | 350,339 | 350,498 | 350,674 | 349,950 | 350,960 | 349,906 | 350,025 | 350,130 | 350,560 | **3,510,895** |

`3,510,895` is exactly what the agent returned. All ten shards are being summed. **No
correctness fix is required.**

### Authoritative table: the shards
`vcc_subscription_master_0`…`_9`. See §3 / §3.1 — the parent's extra 10,349,208 rows are
generator output on MSISDN prefixes `2210` and `2219`, and `vcc_auth_user` independently caps
the real subscriber base at ~3.5M.

### One improvement worth making (performance, not correctness)
The loop costs **10 network round trips**. A single statement returns the same total plus the
per-shard breakdown Phase 5 needs for the shard-health grid. Verified working on MariaDB
10.3.39:

```sql
SELECT shard, subs, SUM(subs) OVER () AS grand_total
FROM (
  SELECT '_0' shard, COUNT(*) subs FROM vcc_subscription_master_0
  UNION ALL SELECT '_1', COUNT(*) FROM vcc_subscription_master_1
  UNION ALL SELECT '_2', COUNT(*) FROM vcc_subscription_master_2
  UNION ALL SELECT '_3', COUNT(*) FROM vcc_subscription_master_3
  UNION ALL SELECT '_4', COUNT(*) FROM vcc_subscription_master_4
  UNION ALL SELECT '_5', COUNT(*) FROM vcc_subscription_master_5
  UNION ALL SELECT '_6', COUNT(*) FROM vcc_subscription_master_6
  UNION ALL SELECT '_7', COUNT(*) FROM vcc_subscription_master_7
  UNION ALL SELECT '_8', COUNT(*) FROM vcc_subscription_master_8
  UNION ALL SELECT '_9', COUNT(*) FROM vcc_subscription_master_9
) s ORDER BY shard;
```
Returns `grand_total = 3510895`, identical to the loop.

Trade-off: the loop degrades better — its `try/catch` per shard means one dead shard costs one
count, whereas the single statement fails whole. Given CLAUDE.md's "each tile degrades
independently" rule, **the existing loop is arguably the better choice for the tool**; the
UNION form is the better choice for the Phase 5 per-shard grid, where you want the breakdown
anyway. Not applied — Phase 0 is docs-only.

### Diagnostic: separate real from generated
Useful when sanity-checking any subscriber number:
```sql
SELECT LEFT(MSISDN,4) AS prefix, COUNT(*) AS n,
       COUNT(DISTINCT RATE_PLAN) AS distinct_rate_plans
FROM vcc_subscription_master
GROUP BY prefix ORDER BY n DESC;
-- prefix 2210 with 50 distinct rate plans  => generated
-- prefix 2217/2213 with 1-2 rate plans     => real
```
