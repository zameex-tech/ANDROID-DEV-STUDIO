# HAALA WALLET — Room Database Architecture

| Field | Value |
| --- | --- |
| Status | Approved v1 architecture baseline (incorporates §14 implementation decisions) |
| Scope | Local Android Room/SQLite database, domain write/read model, backup, migrations, tests |
| Assumption | Greenfield schema (no existing app database in this repository) |
| Storage | SQLite via AndroidX Room, 64-bit integer minor-unit money |
| Out of scope | Application source code, UI implementation, cloud sync backend, FX conversion |

This document is the source of truth for the HAALA WALLET persistence layer. It defines entities, invariants, write paths, reporting data, backup/restore, migrations, tests, risks, and resolved v1 decisions (§11 records the historical decision register; §13–§14 contain the approved resolutions). It does not create or modify application source files.

---

## 1. Goals and Non-Goals

### 1.1 Goals

- Track money owed **to** the user (**TO BE RECEIVED**) and money owed **by** the user (**TO BE PAID**) as two separate, non-netted account sides for each person.
- Record exactly four economic transaction types.
- Support partial and split repayments through explicit allocation records.
- Support backdated transactions without silently creating historical overpayments.
- Support safe editing and soft deletion with a complete audit trail.
- Store all money as integer minor units and use checked arithmetic everywhere.
- Prevent overpayment at both the obligation level and the account level.
- Make every multi-row mutation atomic, idempotent where applicable, and safe under concurrent access.
- Provide deterministic, consistent data for PDF reports.
- Support portable logical backup/restore plus full-fidelity SQLite file backup/restore guidance.
- Define a forward-only, tested Room migration policy.
- Define essential unit, integration, property, concurrency, and migration tests.
- Record all resolved v1 product/technical decisions explicitly (§13–§14).

### 1.2 Non-Goals for v1

- No automatic netting between TO BE RECEIVED and TO BE PAID. Net balance is derived for display/reporting only.
- No currency other than LKR in v1.
- No currency conversion, exchange rates, or cross-currency allocation.
- No multi-user login or cloud synchronization. The design leaves room for both, but does not implement them.
- No hard deletion of financial history by default; destructive person/transaction deletion requires explicit confirmation.
- No merge restore in v1; restore is replace-only.
- No automatic cloud backup in v1.
- No destructive Room fallback in production.

---

## 2. Domain Model and Core Rules

### 2.1 Person, Account, Transaction, Allocation

- **Person**: a human counterparty (name, optional phone/note). A person can have both a receivable relationship and a payable relationship with the user at the same time.
- **Account**: a logical ledger account identified by `(person, kind, currency)`. There are exactly two kinds per person/currency:
  - `TO_BE_RECEIVED` — money the person owes the user.
  - `TO_BE_PAID` — money the user owes the person.
- **Transaction**: a single economic event on exactly one account. Amounts are always stored as a positive integer in minor units; the transaction type determines the sign of the balance effect.
- **Allocation**: a link from a repayment transaction to an obligation transaction it repays, with a positive minor-unit amount. Allocations are required for every repayment.

Balances are **derived from transactions**, never stored as an editable source of truth. This eliminates balance drift and makes backdating, editing, deletion, backup, and audit reconciliation deterministic.

### 2.2 The Four Transaction Types

| Canonical code | UI label | Account kind | Balance effect | Cash direction | Allocation role |
| --- | --- | --- | --- | --- | --- |
| `LEND` | You gave / Lent | `TO_BE_RECEIVED` | `+amount` (receivable increases) | User pays out | Creates an obligation |
| `RECEIVE_REPAYMENT` | You received | `TO_BE_RECEIVED` | `-amount` (receivable decreases) | User receives | Repayment; allocates to `LEND` obligations |
| `BORROW` | You took / Borrowed | `TO_BE_PAID` | `+amount` (payable increases) | User receives | Creates an obligation |
| `PAY_REPAYMENT` | You paid | `TO_BE_PAID` | `-amount` (payable decreases) | User pays out | Repayment; allocates to `BORROW` obligations |

Correctness rules for types:

- `LEND` and `RECEIVE_REPAYMENT` may only exist on a `TO_BE_RECEIVED` account.
- `BORROW` and `PAY_REPAYMENT` may only exist on a `TO_BE_PAID` account.
- "Received" and "Paid" are always repayment events, not generic income/expense.
- The two sides do not offset each other automatically. If the user owes Alice 500 and Alice owes the user 800, the database records both gross positions separately.
- `LEND` and `BORROW` are **obligations**. `RECEIVE_REPAYMENT` and `PAY_REPAYMENT` are **repayments**.

### 2.3 Balance Formulas

For an account `A`, over active (not soft-deleted) transactions:

```text
TO_BE_RECEIVED balance(A) = Σ LEND.amount - Σ RECEIVE_REPAYMENT.amount
TO_BE_PAID     balance(A) = Σ BORROW.amount - Σ PAY_REPAYMENT.amount
```

For an active obligation `O`:

```text
remaining(O) = O.amount - Σ allocations where obligation_id = O.id
```

Because every repayment is fully allocated to obligations of the same account:

```text
balance(account) = Σ remaining(O) for obligations on the account
```

Both sides and all currencies are isolated: no allocation or aggregate may cross accounts, people, sides, or currencies.

Derived net balance (display/reporting only; never stored as a ledger value and never used for allocation, settlement, or mutation validation):

```text
person net balance (per currency) = closing TO_BE_RECEIVED - closing TO_BE_PAID
wallet-wide net balance (per currency) = Σ person closing TO_BE_RECEIVED - Σ person closing TO_BE_PAID
```

Both separate ledger balances and the derived net balance must be shown per person and wallet-wide. The net value never nets away, replaces, or hides the two gross ledgers. Wallet-wide totals include the outstanding balances of archived people. In v1 the only currency is LKR (§13–§14).

### 2.4 Partial and Split Repayments

- A repayment may be smaller than its obligation: one obligation can have many allocations from different repayments.
- A repayment may cover multiple obligations: one repayment may be split across several obligations.
- Allocation amounts are positive minor units. The sum of allocations for a repayment must equal the repayment amount exactly.
- An obligation's total allocations may not exceed its amount.
- The UI may propose a deterministic FIFO allocation (oldest eligible obligation first, then `recorded_at`, then `id`), but the persisted result is always an explicit allocation set. Manual split editing is supported by the same command contract.
- An obligation's `remaining` is derived; it is never stored as a mutable column.

### 2.5 Backdated Transactions

- `effective_date` is a user-facing calendar date stored as `LocalDate.toEpochDay()` (`INTEGER`). It is not an instant and is never converted through a timezone.
- `recorded_at`, `created_at`, and `updated_at` are UTC epoch milliseconds (`INTEGER`) used for audit and tie-breaking only.
- Effective dates may precede `recorded_at`. Past-dated transactions are allowed, including dates before the account's `opened_on` date or person creation; `opened_on` is metadata and does not restrict `effective_date`. By default, future-dated entries are rejected; a settings flag may allow them later.
- Accounting semantics are **date-level buckets**: a repayment may allocate to any obligation whose `effective_date <= repayment.effective_date`, including the same day. End-of-day cumulative balance must never be negative.
- Display/report/validation ordering is deterministic: `(effective_date, same_day_order, recorded_at, id)`, where same-day obligations (`LEND`, `BORROW`) sort before same-day repayments (`RECEIVE_REPAYMENT`, `PAY_REPAYMENT`). This ordering keeps same-day running balances non-negative and avoids misleading negative intermediate balances; within obligations and within repayments the tie-break is `(recorded_at, id)`.
- Every create, edit, or delete that changes an account's obligations or allocations revalidates the affected account inside the same write transaction. Validation uses checked arithmetic and fails if any historical date would become overpaid.
- Adding an earlier obligation increases capacity and cannot cause overpayment. Adding an earlier repayment is allowed only if eligible obligations on or before that date have enough unallocated capacity.
- Moving an obligation's date after an allocated repayment's date is rejected unless the edit also supplies a valid reallocation plan. Moving a repayment's date before an allocated obligation's date is likewise rejected unless reallocated.

### 2.6 Required Invariants

These invariants must hold after every committed operation and after every restore. They are collectively referred to as `LedgerInvariants`.

1. `amount_minor > 0` for every transaction and allocation.
2. Every transaction's type is compatible with its account kind.
3. Every active obligation has `Σ allocations <= obligation.amount`.
4. Every active repayment has at least one allocation and `Σ allocations == repayment.amount`.
5. Every allocation links:
   - a `RECEIVE_REPAYMENT` to a `LEND`, or a `PAY_REPAYMENT` to a `BORROW`;
   - transactions on the same account;
   - active (non-deleted) transactions;
   - repayment date `>=` obligation date.
6. No allocation references a soft-deleted transaction.
7. Every active account has non-negative cumulative balance at every effective date, and at present.
8. An obligation's remaining amount equals its amount minus its active allocations; it is never negative.
9. Deleted transactions are excluded from balances, lists, and default reports; audit history is retained.
10. Every successful write command writes exactly one aggregate audit event in the same database transaction; the event identifies every affected transaction and allocation ID (§3.7).
11. Updates increment `version`; a stale version is rejected. Deleted rows cannot be edited.
12. All monetary arithmetic uses checked 64-bit integer operations; overflow is an error, never a wrap or a float.
13. Transactions, allocations, audit, and idempotency records are written atomically.
14. Default reports include only active transactions, in deterministic order, with separate currencies and separate account sides, plus clearly labeled derived net balances where required.
15. Every transaction amount is `<= 9,999,999,999` minor units (Rs 99,999,999.99), and every account's cumulative/outstanding balance at every effective date and at present is `<= 99,999,999,999` minor units (Rs 999,999,999.99).
16. Only LKR accounts and transactions exist in v1.
17. An account may be closed only when its derived closing balance is zero.

---

## 3. Database Schema

### 3.1 Entity Relationship Overview

```mermaid
erDiagram
    CURRENCIES ||--o{ ACCOUNTS : denominates
    PEOPLE ||--o{ ACCOUNTS : owns
    ACCOUNTS ||--o{ TRANSACTIONS : contains
    TRANSACTIONS ||--o{ REPAYMENT_ALLOCATIONS : "repayment side"
    TRANSACTIONS ||--o{ REPAYMENT_ALLOCATIONS : "obligation side"
    PEOPLE ||--o{ REPORT_EXPORTS : optional_subject
    ACCOUNTS ||--o{ REPORT_EXPORTS : optional_subject
    WALLET_SETTINGS ||--|| CURRENCIES : default_currency
```

Conventions:

- SQLite column types: `TEXT` for identifiers, enum codes, ISO codes, notes, JSON; `INTEGER` for 64-bit minor units, epoch days, epoch milliseconds, booleans (`0`/`1`), versions, and counters.
- Primary keys are application-generated UUIDv4 `TEXT` identifiers (canonical lowercase hyphenated form). UUIDv4 is the only ID format in v1; ULID and UUIDv7 are not used. Client-generated IDs make backup/restore deterministic and avoid autoincrement collisions.
- Enum values are stored as explicit stable strings, never ordinals. Codes are never renamed in place; renaming requires a migration and converter compatibility.
- `created_at`/`updated_at`/`recorded_at` are UTC epoch milliseconds from an injected `Clock`.
- `effective_date`/`opened_on`/`as_of_date` are epoch days from an injected date source.
- `deleted_at` is nullable; non-null means soft-deleted. Queries must filter `deleted_at IS NULL` unless explicitly reading history.
- Room annotations express primary keys, foreign keys, indices, uniqueness, `NOT NULL`, and defaults. `CHECK` constraints and triggers are additional database hardening where the chosen Room/SQLite version supports them; the repository validation remains mandatory either way. All hardening must be recreated and tested through migrations.

### 3.2 `currencies`

Stores the supported currency catalog so every account sharing a currency code uses the same minor-unit scale.

| Column | Type | Constraints / notes |
| --- | --- | --- |
| `code` | TEXT | PK, ISO 4217 uppercase, length 3 |
| `scale` | INTEGER | NOT NULL, 0..4 (v1 seeds/accepts only LKR with scale 2; other scales are future catalog capability only) |
| `name` | TEXT | NOT NULL, display name; not used for calculations |

In v1, seed LKR only at database creation and in migrations; every account and every restored backup must use LKR (scale 2). The generic `scale` column is retained for future migrations, but creation/import of any other currency is rejected with `CurrencyNotSupported` in v1. Never reinterpret existing money when a currency's scale changes; that requires an explicit data migration.

### 3.3 `people`

| Column | Type | Constraints / notes |
| --- | --- | --- |
| `id` | TEXT | PK |
| `name` | TEXT | NOT NULL, non-blank after trim |
| `normalized_name` | TEXT | NOT NULL, lowercase/trimmed/diacritic-normalized for search |
| `phone` | TEXT | Nullable; not unique by default |
| `note` | TEXT | Nullable |
| `is_archived` | INTEGER | NOT NULL DEFAULT 0, CHECK IN (0,1) |
| `created_at` | INTEGER | NOT NULL |
| `updated_at` | INTEGER | NOT NULL |
| `deleted_at` | INTEGER | Nullable; soft delete only |
| `version` | INTEGER | NOT NULL DEFAULT 1, CHECK > 0 |

Indices: `(normalized_name)`, `(is_archived, deleted_at)`, `(deleted_at)`. Names are not unique; two people may share a name.

Person rules:

- Archiving hides a person from new-entry pickers but preserves history and balances.
- A person with any transaction/account history cannot be hard-deleted. Soft delete/archive is the normal removal path. Hard delete is allowed only for a person with zero accounts/transactions/report references, requires explicit user confirmation, and is audited.

### 3.4 `accounts`

| Column | Type | Constraints / notes |
| --- | --- | --- |
| `id` | TEXT | PK |
| `person_id` | TEXT | NOT NULL, FK → `people(id)` ON DELETE RESTRICT |
| `kind` | TEXT | NOT NULL, CHECK IN (`TO_BE_RECEIVED`, `TO_BE_PAID`) |
| `currency_code` | TEXT | NOT NULL, FK → `currencies(code)` ON DELETE RESTRICT |
| `opened_on` | INTEGER | NOT NULL, epoch day |
| `closed_at` | INTEGER | Nullable, epoch milliseconds; closed accounts reject new transactions |
| `created_at` | INTEGER | NOT NULL |
| `updated_at` | INTEGER | NOT NULL |
| `version` | INTEGER | NOT NULL DEFAULT 1, CHECK > 0 |

Constraints and indices:

- UNIQUE `(person_id, kind, currency_code)` — at most one receivable and one payable account per person per currency.
- Index `(person_id)` and `(person_id, kind)`.

Account rules:

- Accounts are created lazily by the service with an atomic "insert if absent, then select" inside a transaction.
- `opened_on` is informational and does not bound transaction `effective_date`; past-dated transactions may predate account creation (§2.5).
- Balance is derived; there is no editable balance column. Balance must never exceed 99,999,999,999 minor units at any effective date or at present.
- `person_id`, `kind`, and `currency_code` are immutable after creation. Changing them is a delete/recreate operation, which is rejected if the account has transactions.
- Closing is allowed only when the account's derived closing balance is zero; attempting to close an account with an outstanding balance is rejected with `AccountHasOutstandingBalance`. A closed account rejects new transactions. Reopening is an explicit audited update.

### 3.5 `transactions`

| Column | Type | Constraints / notes |
| --- | --- | --- |
| `id` | TEXT | PK |
| `account_id` | TEXT | NOT NULL, FK → `accounts(id)` ON DELETE RESTRICT |
| `type` | TEXT | NOT NULL, CHECK IN (`LEND`, `RECEIVE_REPAYMENT`, `BORROW`, `PAY_REPAYMENT`) |
| `amount_minor` | INTEGER | NOT NULL, CHECK `amount_minor > 0` |
| `effective_date` | INTEGER | NOT NULL, epoch day |
| `note` | TEXT | NOT NULL DEFAULT `''` |
| `recorded_at` | INTEGER | NOT NULL, UTC epoch millis; immutable |
| `updated_at` | INTEGER | NOT NULL, UTC epoch millis |
| `deleted_at` | INTEGER | Nullable, UTC epoch millis |
| `deleted_reason` | TEXT | Nullable |
| `idempotency_key` | TEXT | Nullable; unique when non-null |
| `idempotency_hash` | TEXT | Nullable; canonical hash of create command; paired with key |
| `origin` | TEXT | NOT NULL DEFAULT `MANUAL`, CHECK IN (`MANUAL`, `IMPORT`, `RESTORE`, `MIGRATION`) |
| `version` | INTEGER | NOT NULL DEFAULT 1, CHECK > 0 |

Constraints and indices:

- Unique index on `idempotency_key` (SQLite allows multiple NULLs).
- Index `(account_id, deleted_at, effective_date, recorded_at, id)` for account statements and validation.
- Index `(account_id, type, deleted_at)` for obligation/repayment queries.
- Index `(deleted_at, effective_date)` for global report queries.
- Pairing rule: `idempotency_key` and `idempotency_hash` are either both NULL or both non-NULL.
- Service-enforced amount limit: `amount_minor <= 9,999,999,999` (Rs 99,999,999.99), in addition to the positive-amount check.

**Type/account compatibility** is a required invariant. Room table annotations cannot express a cross-table condition, so it must be validated in the repository and, if using triggers, enforced with insert/update triggers that abort when `transactions.type` does not match the account's `kind`. Every path that writes transactions, including restore, must run the same invariant check.

### 3.6 `repayment_allocations`

| Column | Type | Constraints / notes |
| --- | --- | --- |
| `repayment_id` | TEXT | NOT NULL, FK → `transactions(id)` ON DELETE RESTRICT |
| `obligation_id` | TEXT | NOT NULL, FK → `transactions(id)` ON DELETE RESTRICT |
| `amount_minor` | INTEGER | NOT NULL, CHECK `amount_minor > 0` |
| `created_at` | INTEGER | NOT NULL |
| `updated_at` | INTEGER | NOT NULL |

Constraints and indices:

- Composite PK `(repayment_id, obligation_id)` prevents duplicate links for the same pair.
- CHECK `repayment_id <> obligation_id`.
- Index `(obligation_id)` for remaining/allocated queries.
- No database cascade: transaction deletion is soft-delete plus explicit allocation removal/reassignment in the repository. `ON DELETE RESTRICT` makes accidental hard deletion fail loudly.

The repository owns all allocation invariants from §2.6. In particular, allocation rows must be validated for transaction type pair, same account, active status, date ordering, and amount sums inside the write transaction. A backup restore must not insert allocations blindly; it must validate the complete graph first.

### 3.7 `audit_log`

Append-only history for financial and structural mutations.

| Column | Type | Constraints / notes |
| --- | --- | --- |
| `id` | TEXT | PK |
| `entity_type` | TEXT | NOT NULL, e.g. `TRANSACTION`, `PERSON`, `ACCOUNT`, `ALLOCATION`, `BACKUP`, `SETTINGS` |
| `entity_id` | TEXT | NOT NULL (not a FK; polymorphic) |
| `action` | TEXT | NOT NULL, e.g. `CREATE`, `UPDATE`, `SOFT_DELETE`, `RESTORE`, `ALLOCATION_REPLACE`, `ARCHIVE` |
| `occurred_at` | INTEGER | NOT NULL, UTC epoch millis |
| `actor` | TEXT | Nullable; local profile/device identifier |
| `correlation_id` | TEXT | NOT NULL, groups all writes of one user operation |
| `reason` | TEXT | Nullable |
| `before_json` | TEXT | Nullable; canonical snapshot before mutation |
| `after_json` | TEXT | Nullable; canonical snapshot after mutation |
| `entity_version` | INTEGER | Nullable; version after mutation |

Indices: `(entity_type, entity_id, occurred_at)`, `(occurred_at)`, `(correlation_id)`.

Rules:

- Each successful `LedgerService` write command writes exactly one aggregate audit row in the same database transaction as all its ledger changes. The row's `correlation_id` identifies the command; `before_json` and `after_json` include every affected transaction ID and allocation ID (with before/after fields as applicable), not only the primary entity. A failed operation leaves no audit row.
- `entity_type`/`entity_id` identify the primary entity of the command; all other affected transaction and allocation IDs are recorded in the aggregate before/after snapshots.
- Audit is never updated or deleted by normal DAOs. Only an explicit retention/purge migration or maintenance job may remove old audit data, and that must be a documented product decision.
- Before/after snapshots include transaction fields and, for transaction operations, the complete allocation set (including every allocation ID) so an edit can be reconstructed.
- Audit contains PII (names/notes); treat backups and logs with the same privacy controls as the main database.

### 3.8 `wallet_settings`

Singleton row (`id = 1`) holding wallet-level metadata and defaults.

| Column | Type | Constraints / notes |
| --- | --- | --- |
| `id` | INTEGER | PK, CHECK `id = 1` |
| `wallet_id` | TEXT | NOT NULL, UNIQUE; stable identifier for backups |
| `default_currency_code` | TEXT | NOT NULL, FK → `currencies(code)` ON DELETE RESTRICT |
| `allow_future_dated` | INTEGER | NOT NULL DEFAULT 0, CHECK IN (0,1) |
| `default_allocation_strategy` | TEXT | NOT NULL DEFAULT `FIFO`, CHECK IN (`FIFO`, `MANUAL`) |
| `created_at` | INTEGER | NOT NULL |
| `updated_at` | INTEGER | NOT NULL |
| `last_backup_at` | INTEGER | Nullable |
| `last_restore_at` | INTEGER | Nullable |
| `schema_metadata_version` | INTEGER | NOT NULL DEFAULT 1 |

`wallet_settings` stores only wallet identity and ledger-domain configuration. User-interface/app preferences — theme, language, WhatsApp sharing preference, and report preferences — are stored in Android DataStore (§3.10), not in this table, and are included in logical backups (§7.1). `default_currency_code` is seeded/configured to `LKR` in v1.

### 3.9 `report_exports`

Metadata and immutable snapshot for generated PDF reports. This is not the ledger; it makes every exported PDF discoverable and reproducible via its required `model_json` snapshot.

| Column | Type | Constraints / notes |
| --- | --- | --- |
| `id` | TEXT | PK |
| `report_type` | TEXT | NOT NULL, CHECK IN (`PERSON_STATEMENT`, `TO_BE_RECEIVED_REPORT`, `TO_BE_PAID_REPORT`, `ACCOUNT_STATEMENT`, `ALL_PEOPLE_SUMMARY`, `AUDIT_LOG`) |
| `generated_at` | INTEGER | NOT NULL, UTC epoch millis |
| `as_of_date` | INTEGER | Nullable, epoch day |
| `from_date` | INTEGER | Nullable, epoch day |
| `person_id` | TEXT | Nullable, FK → `people(id)` ON DELETE SET NULL |
| `account_id` | TEXT | Nullable, FK → `accounts(id)` ON DELETE SET NULL |
| `currency_code` | TEXT | Nullable, FK → `currencies(code)` ON DELETE RESTRICT |
| `parameters_json` | TEXT | NOT NULL |
| `model_json` | TEXT | NOT NULL; immutable canonical JSON report-data snapshot for exact reproduction |
| `file_uri` | TEXT | Nullable; app-private or SAF URI for the PDF |
| `file_sha256` | TEXT | Nullable; hash of the generated PDF bytes |
| `model_schema_version` | INTEGER | NOT NULL DEFAULT 1 |

Indices: `(report_type, generated_at)`, `(person_id, generated_at)`, `(account_id, generated_at)`.

Every exported PDF must have an immutable `model_json` snapshot containing the complete report model needed to reproduce it; the snapshot is written with the `report_exports` row and is never updated after creation. The `model_schema_version` versions that JSON shape. Storing the PDF binary in SQLite is not recommended; store the file outside the database and keep a URI/hash here.

### 3.10 App Preferences (Android DataStore)

Non-ledger preferences are stored in Android DataStore outside Room:

- theme;
- language (default: Simple English);
- WhatsApp sharing preference (default: OFF);
- report preferences (default report options such as date/filter/display preferences, excluding generated report snapshots which belong in `report_exports`).

These values never participate in ledger invariants or money calculations. They are included in every logical backup as `appSettings` (§7.1) and restored with wallet data; defaults are used if DataStore is absent, with a backup/restore warning when settings are missing.

---

## 4. Money Representation and Checked Arithmetic

### 4.1 Storage Rules

- All money is stored as `INTEGER` minor units mapped to Kotlin `Long` (SQLite signed 64-bit integer). Never store money as `REAL`, `Float`, `Double`, formatted text, or decimal string in the database.
- A transaction inherits its currency and scale from its account; no transaction can be stored with a different scale. The scale is read from `currencies.scale`.
- Amounts on transactions and allocations are strictly positive; direction is encoded by transaction type. `Long.MIN_VALUE` is never a valid money value.
- SQLite's signed 64-bit range is approximately ±9.22 × 10^18 minor units, but v1 enforces much lower business limits (LKR scale 2):
  - **Supported currency:** LKR only.
  - **Maximum single transaction:** Rs 99,999,999.99 = `9,999,999,999` minor units.
  - **Maximum outstanding/cumulative balance per account:** Rs 999,999,999.99 = `99,999,999,999` minor units (at every effective date and at present).
  - Limits are enforced with checked arithmetic on create, edit, and restore; values above a limit are rejected with a domain error (`TransactionLimitExceeded` or `BalanceLimitExceeded`), never clamped or wrapped. This also preserves ample headroom for aggregate calculations.

### 4.2 Domain Value Type

Use a small domain type (for example a `@JvmInline value class MinorUnits(val value: Long)` or a `Money` wrapper carrying `(amountMinor, currencyCode, scale)`) rather than raw `Long` throughout domain logic. Construction must reject `<= 0` for transaction amounts and reject values that overflow parsing. Keep Room entities as raw `Long` columns and convert at the boundary; do not use a `TypeConverter` that hides arithmetic or serializes money as text.

### 4.3 Checked Arithmetic Rules

- Use `Math.addExact`, `Math.subtractExact`, `Math.multiplyExact`, and `Math.negateExact` (or Kotlin checked equivalents) for every sum, delta, allocation sum, remaining amount, running balance, and JSON numeric conversion.
- Never negate `Long.MIN_VALUE`; never take `abs(Long.MIN_VALUE)`; never cast a `Long` to `Int` without a range check.
- Reject zero, negative absolute amounts, extra fractional digits, non-digit characters, and out-of-range values when parsing input. Do not round user input silently.
- Domain errors must be explicit: `AmountOverflow`, `InvalidAmount`, `CurrencyScaleMismatch`, `AllocationSumMismatch`, `Overpayment`, etc. An `ArithmeticException` from checked math must be caught and mapped, never wrapped into a wrong number.
- SQL aggregates: `COALESCE(SUM(amount_minor), 0)` over integer columns is acceptable for simple read models because SQLite raises an integer-overflow error rather than wrapping when all inputs are integers. Never use `TOTAL()` (it returns floating point). Critical write validation and report running balances must still be computed in Kotlin with checked arithmetic so overflow produces a domain error and not a raw SQLite exception. Do not mix integer and real expressions in money SQL.

### 4.4 Parsing and Formatting

- Parse user input as a decimal string into minor units for the account's scale. For scale 2, `"1234.56"` becomes `123456`; scale 0 accepts no fractional part; scale 3 accepts three fraction digits. Extra fraction digits are rejected, not rounded.
- Parse without `Double`/`Float` and without binary floating-point arithmetic. Use digit-by-digit integer parsing or `BigDecimal` followed by `longValueExact()` and scale validation, and map overflow to `AmountOverflow`.
- Format only at presentation/PDF time. Compute whole and fractional minor units with integer division/remainder or `BigDecimal.valueOf(minor, scale)`; use locale-aware grouping/currency symbols only in the renderer. The stored and reported integer values remain canonical.
- Use the account's currency scale snapshot for formatting. If a currency's scale ever changes, do not reinterpret old values; migrate explicitly.

### 4.5 Overflow Policy

If any sum would overflow 64-bit minor units, or would exceed the v1 transaction/account balance limits in §4.1, reject the operation with `AmountOverflow`/`TransactionLimitExceeded`/`BalanceLimitExceeded` and leave the database unchanged. Do not clamp, wrap, or switch to floating point. Tests must exercise `Long.MAX_VALUE` boundaries, multiple large transactions whose sum overflows, the v1 LKR limits exactly (at-limit accepted, limit+1 rejected), and negative/abs edge cases.

---

## 5. Write Model and Atomic Operations

### 5.1 Layer Boundaries

```text
UI / ViewModel
   │  domain commands, validated input, expected versions
   ▼
LedgerService / WalletRepository   ← single public write facade
   │  opens db.withTransaction { … }, validates invariants, writes + audit
   ▼
DAOs + RoomDatabase                 ← SQL only, internal write visibility
   │
SQLite (WAL, foreign keys, constraints)
```

- Write DAOs are not exposed to UI code. All transaction/account/allocation writes go through one repository/service that owns the `LedgerInvariants`.
- DAOs perform SQL queries only. Business validation lives in the service/domain layer.
- Multi-row operations use `database.withTransaction { … }` (Room KTX) or an equivalent transactional boundary. A DAO method annotated `@Transaction` may be used only when the whole operation is inside one DAO call; the service boundary is preferred for multi-step logic.
- Never run validation in one transaction and writes in another. Read → validate → write must happen under one write transaction so another writer cannot change balances between the check and the commit.
- Keep transactions short: no PDF rendering, file I/O, network, or long loops inside a transaction. Build immutable report models inside a read transaction, then render outside it.
- Inject `Clock`, date provider, and ID generator for testability.

### 5.2 Command Set

| Command | Purpose | Atomic writes |
| --- | --- | --- |
| `CreatePerson` / `UpdatePerson` / `ArchivePerson` / `DeleteEmptyPerson` | Person lifecycle (deletion requires explicit confirmation) | Person row + audit |
| `RecordTransaction` | Create `LEND`, `RECEIVE_REPAYMENT`, `BORROW`, or `PAY_REPAYMENT`, optionally supplying allocations | Account ensure + transaction + allocations + validation + audit |
| `EditTransaction` | Change amount, effective date, note, and/or allocation plan | Version check + update + allocation replacement + full revalidation + audit |
| `DeleteTransaction` | Soft-delete repayment (and allocations) or obligation (with optional reallocation plan); explicit confirmation required | Version check + soft delete + allocation changes + revalidation + audit |
| `CloseAccount` / `ReopenAccount` | Operational account state; `CloseAccount` requires zero derived balance | Account update + audit |
| `RestoreBackup` | Replace all wallet data from validated encrypted backup (replace-only in v1) | Automatic safety backup + delete in reverse dependency order + insert parents-first + validate + audit |

Destructive commands (`DeleteTransaction`, person deletion) require an explicit confirmation from the user before execution; the service rejects a command without that confirmation with `ConfirmationRequired`.

### 5.3 Create Transaction Flow

Inside one `withTransaction`:

1. Validate command shape: non-blank person, valid type, positive amount within the single-transaction limit, LKR currency with scale 2, valid date (future date rejected unless `allow_future_dated`; past dates allowed even before account creation), note normalization, idempotency key/hash if present.
2. Resolve person (must not be deleted; archived/closed-account rules apply) and ensure the account for `(person, kind implied by type, currency)` exists. Create it atomically if missing.
3. Insert the transaction row. For a repayment, allocations must be supplied or generated by the deterministic auto-allocator; for an obligation, no allocations are allowed.
4. Validate the allocation plan and run `validateAccount(accountId)` over the active graph, including account balance limit checks.
5. Insert/replace allocation rows for a repayment.
6. Insert the single aggregate audit event with before/after snapshots including every affected transaction and allocation ID and the command correlation ID.
7. Commit. Any exception rolls back all rows.

Idempotency handling:

- A unique index on `transactions.idempotency_key` (non-null) protects against duplicate taps/retries.
- Store a canonical hash of the create command in `idempotency_hash`.
- On a unique-key conflict inside the transaction, rollback, then read the existing transaction:
  - same hash → return the existing result as a successful idempotent replay;
  - different hash → return `IdempotencyConflict` without modifying data.
- Scope keys to create-transaction commands. Do not reuse a key after soft delete for a different command.

### 5.4 Validation Algorithm (`validateAccount`)

Validation runs inside the write transaction after changes to obligations/allocations or attributes that affect date/amount, and as a read-only audit check before commit. It can be implemented as a deterministic replay over the affected account:

1. Load all active transactions for the account ordered deterministically by `(effective_date, same_day_order, recorded_at, id)`, with obligations before repayments on the same date.
2. Load all allocations whose repayment and obligation belong to the account (active transactions only). Reject any allocation referencing a missing or deleted transaction.
3. Verify every transaction type matches the account kind, currency is LKR, and every amount is within the single-transaction limit. Verify every allocation type pair (`RECEIVE_REPAYMENT→LEND`, `PAY_REPAYMENT→BORROW`), same account, and `obligation.effective_date <= repayment.effective_date`.
4. Fold obligations and allocations with checked arithmetic:
   - `allocated[obligation] = Σ allocation.amount`, never exceeding `obligation.amount`;
   - `allocated[repayment] = Σ allocation.amount`, exactly equal to `repayment.amount`, and at least one allocation;
   - remaining per obligation `= amount - allocated >= 0`.
5. Track per-account and per-date cumulative balance using checked arithmetic; ensure balance never becomes negative at the end of any effective date and never exceeds 99,999,999,999 minor units. The allocation rules above mathematically imply non-negative cumulative balance, but the replay asserts it explicitly as defense in depth.
6. Return a structured validation error on the first violation, or success. Never partially compensate with negative amounts.

For performance, the common case may first run indexed constraint queries (sum allocations per obligation, sum allocations per repayment, offending date join), followed by replay. For personal-finance scale, replaying one account is small and simpler to prove correct. Benchmark the chosen strategy (§9) and revisit if accounts grow very large.

### 5.5 Editing Semantics

Editable fields and rules:

| Entity | Editable fields | Rules |
| --- | --- | --- |
| Person | `name`, `phone`, `note`, `is_archived` | Normalize name; archive preserves history; no balance impact |
| Account | `closed_at` (close/reopen) | Structural fields immutable; close requires derived balance = 0; close blocks new transactions; an account with outstanding balance cannot be closed |
| Obligation (`LEND`/`BORROW`) | `amount_minor`, `effective_date`, `note` | New amount ≥ sum of allocations; new date ≤ effective date of every allocation's repayment; otherwise supply a valid allocation plan. Existing allocations are retained when valid. |
| Repayment (`RECEIVE_REPAYMENT`/`PAY_REPAYMENT`) | `amount_minor`, `effective_date`, `note`, allocation plan | New allocation sum must equal new amount; all allocations must satisfy date/capacity rules; if existing plan becomes invalid, explicit reallocation plan is required. |
| Any transaction | `type`, `account_id` (person/kind/currency) | Immutable in v1. To change type or account, delete and recreate with audit; this avoids ambiguous conversion between obligation and repayment. |

Edit flow:

1. Start `withTransaction`; load active transaction and verify `expectedVersion == row.version` (optimistic concurrency).
2. Validate immutable fields are unchanged; compute new values.
3. For a repayment, replace the allocation set atomically if an allocation plan is provided or existing allocations are invalid; for an obligation, delete/reject any attempt to add allocations.
4. Run `validateAccount(accountId)` for both old and new account if account could change (it cannot in v1, so one account suffices).
5. Update row with `WHERE id = :id AND version = :expectedVersion AND deleted_at IS NULL`, increment version; if affected rows != 1, rollback and return `VersionConflict` or `NotFound`.
6. Write the single aggregate audit event with complete before/after state (including every affected transaction and allocation ID) and commit.

### 5.6 Deletion Semantics

Deletion is soft delete by default (`deleted_at`, `deleted_reason`, `updated_at`, version increment) plus an aggregate audit event. No financial row is physically removed by normal operations. Every delete command for a person or transaction requires explicit user confirmation before execution; without confirmation the service rejects it with `ConfirmationRequired`.

- **Delete repayment**: in one transaction, mark the repayment deleted, delete its allocation rows, validate the account (removing a repayment only increases capacity, so it should pass unless data was already corrupt), and write audit. Obligations' remaining amounts increase accordingly.
- **Delete obligation with no allocations**: mark deleted, validate account, audit. Capacity decreases by the unused obligation amount; the balance remains non-negative if all repayments are allocated to other obligations.
- **Delete obligation with allocations**: default behavior is to reject with `ObligationHasAllocations` unless the command supplies a replacement allocation plan that moves the freed allocations to other eligible active obligations (same account, obligation date ≤ repayment date, capacity available). Apply deletion and replacement allocations atomically, then validate. Never cascade-delete repayments silently.
- **Delete person**: requires no accounts/transactions; otherwise reject and require archive/soft delete. Person soft delete hides the person but retains history for reports/audit.
- **Restore deleted transaction**: not part of v1. If added later, validate all invariants and version on restore; treat it as a new audited mutation.

### 5.7 Backdated Mutation Checks

- On create/update, check `effective_date <= today` unless `allow_future_dated = 1`. Use the injected date provider; never rely on device wall-clock inside low-level SQL. Any past date is permitted, including dates before account creation/person creation.
- After any mutation touching an account, call `validateAccount` regardless of whether the date is past or present. This catches edits/backdates that invalidate historical allocations.
- Repayment allocation eligibility: an obligation is eligible only when it is active, on the same account, has remaining capacity, and `obligation.effective_date <= repayment.effective_date`.
- If an obligation date is moved later than an allocated repayment, reject unless the caller provides a new allocation plan that remaps the repayment to other eligible obligations.
- If a repayment date is moved earlier than an allocated obligation, reject unless explicit reallocation resolves it.
- Adding a backdated obligation increases capacity from its date forward. Adding a backdated repayment must fit capacity available on or before its date; otherwise return `Overpayment` with the available amount on that date and the requested amount.

### 5.8 Atomicity, Concurrency, and Conflict Handling

- SQLite/Room serializes write transactions. All validation + writes happen in one transaction, so two concurrent repayments cannot both pass a stale balance check.
- Enable WAL journaling for normal operation and verify foreign key enforcement is on (`PRAGMA foreign_keys = ON` or the Room equivalent) in database configuration and tests. Foreign key checks must be active for all normal operations.
- Optimistic concurrency: update/soft-delete statements include `version` in the predicate; on mismatch return `VersionConflict` and let the caller reload/retry explicitly. Never overwrite a newer edit.
- Idempotency: retries of the same create command return the original transaction; conflicting payloads return `IdempotencyConflict`.
- Transaction failures throw/return a typed domain error; Room rolls back all changes including audit and allocations. No partial allocation state is ever visible.
- Flows (`Flow<List<...>>`, balance observables) are invalidated by Room after commit. UI should consume derived read queries, not cache mutable balances.

### 5.9 Error Taxonomy

```text
DomainError
├── ValidationError(InvalidAmount | InvalidDate | FutureDateNotAllowed | InvalidInput | ConfirmationRequired)
├── CurrencyNotSupported
├── TransactionLimitExceeded / BalanceLimitExceeded
├── AmountOverflow
├── CurrencyMismatch / CurrencyScaleMismatch
├── NotFound (Person | Account | Transaction)
├── AlreadyDeleted / ArchivedPerson / ClosedAccount / AccountHasOutstandingBalance
├── Overpayment(accountId, effectiveDate, requested, available)
├── AllocationError(SumMismatch | TypeMismatch | AccountMismatch | DateInvalid | ExceedsObligation | MissingAllocation)
├── ObligationHasAllocations
├── VersionConflict
├── IdempotencyConflict
└── BackupError(Format | Checksum | SchemaVersion | ReferentialIntegrity | InvariantViolation | Authentication | UnsupportedRestoreMode)
```

All errors are non-destructive: the caller receives a reason and the database remains unchanged.

---

## 6. Read Model and PDF Report Data

### 6.1 Query Principles

- Default reads filter `deleted_at IS NULL`. History/audit queries explicitly opt in.
- Balances and remaining amounts are computed from active transactions and allocations; no cached balance is authoritative.
- All report data is built inside one short read transaction/snapshot so the header, lines, allocations, and totals are mutually consistent even if a write occurs during PDF rendering.
- Use checked arithmetic when folding report lines and computing opening/closing balances. SQL may pre-filter/order rows, but Kotlin performs the final folds so overflow maps to `AmountOverflow`.
- Reports never sum across currencies. They show the two account sides separately and may also show the clearly labeled derived net balance (`TO_BE_RECEIVED - TO_BE_PAID`) per currency; net balance never replaces or hides separate gross ledger sections. Wallet-wide totals include archived people's outstanding balances.
- Ordering is always deterministic: `(effective_date, same_day_order, recorded_at, id)` for statement lines, where same-day obligations sort before same-day repayments; `(normalized_name, id)` for people lists.

### 6.2 Report Data Structures

Conceptual immutable model (not source code):

```text
ReportEnvelope
  reportId, reportType, generatedAt, asOfDate, fromDate?
  walletId, appVersion, roomSchemaVersion, locale, timezone
  filters, modelSchemaVersion, sourceSnapshotHash?

PersonSummary
  personId, displayName, isArchived
  receivable: List<CurrencyBalance>   // TO_BE_RECEIVED (gross, always shown)
  payable:    List<CurrencyBalance>   // TO_BE_PAID (gross, always shown)
  derivedNetBalance: List<CurrencyBalance> // display/report only = receivable - payable per currency; never replaces gross ledgers

CurrencyBalance
  currencyCode, scale, balanceMinor

AccountStatement
  accountId, personId, personName, kind, currencyCode, scale
  asOfDate, fromDate?
  openingBalanceMinor
  lines: List<StatementLine>
  closingBalanceMinor
  totalObligationsMinor, totalRepaymentsMinor
  // optional allocation detail per repayment

StatementLine
  lineNo, effectiveDate, transactionId, type, note
  signedEffectMinor (positive for obligation, negative for repayment)
  runningBalanceMinor
  remainingAfterMinor (for obligations)
  allocations: List<AllocationLine>  // for repayments
  recordedAt, isDeleted=false

AllocationLine
  obligationTransactionId, obligationEffectiveDate, obligationAmountMinor,
  allocatedMinor, obligationRemainingAfterMinor

WalletCurrencyTotals
  currencyCode, scale
  totalReceivableMinor   // includes archived people
  totalPayableMinor      // includes archived people
  derivedNetBalanceMinor // display/report only = totalReceivableMinor - totalPayableMinor

AllPeopleSummary
  asOfDate, rows: List<PersonSummary>, walletTotals: List<WalletCurrencyTotals>
  // walletTotals include outstanding balances of archived people
```

All monetary fields are `Long` minor units plus currency code/scale. PDF code must never receive pre-formatted ambiguous strings or floating-point values for calculation.

### 6.3 Report Queries

| Report | Data needed | Default filters/order |
| --- | --- | --- |
| Person statement | Person, both accounts, all active transactions for person/account(s), allocations for repayments, obligations summary, derived net by currency | `effective_date <= asOfDate` (and optional `fromDate..asOfDate`), deterministic ordering with same-day obligations before repayments; separate receivable/payable sections plus clearly labeled derived net |
| Account statement | One account's active transactions, allocations, running balance | Same ordering; opening = balance of active transactions before `fromDate`; closing = as-of balance |
| To Be Received report | All `TO_BE_RECEIVED` accounts/transactions and per-person + wallet-wide gross receivable plus derived net disclosure as specified | Deterministic name/date order; excludes `TO_BE_PAID` lines from gross receivable totals |
| To Be Paid report | All `TO_BE_PAID` accounts/transactions and per-person + wallet-wide gross payable plus derived net disclosure as specified | Deterministic name/date order; excludes `TO_BE_RECEIVED` lines from gross payable totals |
| All-people summary | Active/archived people with nonzero balances (or optionally all people), grouped by currency and side; wallet totals include archived people's outstanding balances; derived net by currency | Deterministic name order; separate gross ledgers and derived net; v1 LKR only |
| Audit/voided report | `audit_log` plus optionally soft-deleted/voided transactions | Explicit `includeDeleted = true`; clearly marked; not the default financial statement |

As-of rules:

- `asOfDate` is inclusive. `openingBalance` for a `fromDate` is the checked sum of active transactions with `effective_date < fromDate`.
- Running balance starts at opening, applies each line's signed effect, and must equal the direct as-of balance at the end.
- Deleted transactions are excluded even if they existed on the as-of date, because deletion is a current-state soft delete. Every exported PDF stores an immutable `report_exports.model_json` snapshot, so a previously issued PDF can be reproduced from its snapshot or saved PDF/hash.
- A person's archived/deleted state is shown, but financial history remains available for statements. If a person was renamed, current name is used unless the export snapshot stores the historical name.

### 6.4 PDF Rendering Rules

- Build `ReportEnvelope` + report model inside the read transaction; release the transaction; render the PDF from the immutable model.
- Convert minor units to display strings in one centralized formatter using integer/BigDecimal methods and the account/currency scale. Never use `Double`, `Float`, or uncontrolled `NumberFormat` on a `Long` that could be misinterpreted as a major unit.
- Format dates from epoch-day using the report timezone/locale, not the system default mutably. Use UTC or the configured locale consistently; document the chosen timezone (see §11).
- Include report title, person/account identification, `asOfDate`, optional `fromDate`, currency code/scale, generated timestamp, page numbers, and a legend for the four types.
- Include allocation details for repayments (which obligations were repaid and remaining amounts) when the selected report template requests reconciliation detail.
- Escape/encode Unicode names and notes with a font that supports them; wrap long notes safely. Handle very long statements with pagination/streaming.
- Persist `report_exports` metadata, file hash/URI, and the immutable `model_json` snapshot for every exported PDF in a short transaction after successful file creation; the snapshot is never updated. PDF rendering itself stays outside the database transaction.
- v1 report types include individual person statements, separate To Be Received and To Be Paid reports, and an all-people summary (plus account statement and audit report where needed).
- Zero-balance people: include only if the report requests "all people"; default summary may omit zero-balance people to reduce PDF size (product decision, §11).

---

## 7. Backup and Restore

There are two complementary backup mechanisms. The **logical JSON backup** is the primary user-facing export/restore format because it is portable, versioned, validated before touching live data, encrypted with a user passphrase, and replace-only in v1. The **SQLite file snapshot** is an internal full-fidelity device/debug backup for exact schema/data replication and is restored by file replacement.

### 7.1 Logical Backup Format

Use a UTF-8 JSON document (optionally compressed inside an encrypted container). The export container is encrypted with a key derived from a user passphrase; plaintext backups are never written or left behind. Header fields:

```json
{
  "format": "haala-wallet-backup",
  "formatVersion": 1,
  "roomSchemaVersion": 1,
  "appVersion": "x.y.z",
  "exportedAt": "2026-12-26T10:15:30Z",
  "walletId": "…",
  "defaultCurrencyCode": "LKR",
  "counts": {
    "people": 0,
    "accounts": 0,
    "transactions": 0,
    "repaymentAllocations": 0,
    "auditLog": 0,
    "reportExports": 0,
    "currencies": 0,
    "walletSettings": 1,
    "appSettings": 1
  },
  "payload": {
    "currencies": [],
    "people": [],
    "accounts": [],
    "transactions": [],
    "repaymentAllocations": [],
    "auditLog": [],
    "reportExports": [],
    "walletSettings": {},
    "appSettings": {}
  },
  "payloadSha256": "hex-sha256-over-canonical-payload"
}
```

Format rules:

- Amounts are encoded as **decimal strings** in JSON (for example `"amountMinor": "123456"`) or another explicitly documented exact-integer representation, to avoid JavaScript/other parser precision limits. Parsing must use strict integer parsing and checked range validation.
- Dates use ISO `YYYY-MM-DD`; timestamps use ISO-8601 UTC with `Z` (for example `2026-12-26T10:15:30Z`). Epoch day and epoch milliseconds are internal database representations and are never used in backup JSON. This convention is fixed for `formatVersion` 1.
- IDs are preserved exactly as stored (UUIDv4). Include soft-deleted rows/tombstones and all audit rows by default so restore is complete; for a "compact" export option, document exactly what is omitted and whether it is restorable.
- `payloadSha256` is the SHA-256 of the canonical JSON serialization of `payload` (stable key order, UTF-8, no insignificant whitespace). The checksum detects accidental corruption; encryption/authentication is mandatory for tamper resistance and confidentiality.
- `walletId` in the header must match `walletSettings.wallet_id` and is preserved exactly during restore; restore never generates a replacement wallet ID.
- Include `currencies` (LKR only in v1), `walletSettings`, and `appSettings` (Android DataStore values: theme, language, WhatsApp preference, and report preferences). Report PDFs themselves are not embedded; metadata/URIs/hashes and the immutable `model_json` snapshots are included, and missing external PDF files are reported after restore.
- `counts` are verified against parsed payload; a mismatch is a checksum/format error.

### 7.2 Export Procedure

1. Open one read transaction/snapshot (Room transaction or consistent SQLite snapshot) so all tables are read at the same point in time even if writes occur concurrently.
2. Stream/query all tables in deterministic order (currencies, people, accounts, transactions, allocations, audit, report exports, wallet settings, app settings from DataStore).
3. Serialize with the documented ISO date / UTC timestamp / exact integer conversions; compute the SHA-256 over canonical JSON of the payload.
4. Encrypt the export with a key derived from the user's passphrase (§7.5), then write to a temporary file in app-private storage, fsync/close, and atomically rename or copy to the user-selected destination (SAF/app-private). Do not mark backup successful until the encrypted write completes.
5. Optionally update `wallet_settings.last_backup_at` and write a single aggregate `BACKUP_EXPORT` audit event in a separate short transaction (including affected setting/report IDs if relevant). Export itself never mutates ledger data.

For large wallets, use a streaming JSON writer rather than building one huge string/object in memory. If data size can be very large, stage to a temporary file/on-disk SQLite database and validate before finalizing.

### 7.3 Restore Procedure and Validation

Restore is **replace-only in v1** (no merge mode) and **all-or-nothing**. Validation happens before any live-table mutation; before changing live data, the app automatically creates a safety backup of the current wallet; all live writes then happen in one coordinated transaction.

Pre-restore safety backup gate — automatic safety backup (executed after Phase 1 validation, immediately before Phase 2 live mutation):

1. Complete Phase 1 validation/authentication first.
2. Before touching live tables, automatically create an encrypted safety backup of the current live wallet (including DataStore app settings) using the same versioned logical backup format. If the safety backup cannot be written/verified, abort the restore without changing live data. Record its location and outcome so the user can recover the prior state.

Phase 1 — parse and validate (no live writes):

1. Check file magic/format name and `formatVersion`. Reject unsupported newer format versions; migrate supported older backup formats through an explicit backup upgrader (separate from Room schema migration). Decrypt using the user passphrase; reject wrong passphrase/authentication failure cleanly.
2. Check size limits and JSON structure; reject duplicate keys/IDs where required; verify `counts`; verify `payloadSha256` over canonical JSON with constant-time comparison if relevant to integrity.
3. Parse currency codes/scales (must be LKR scale 2 in v1); parse all money strings strictly as positive minor units; parse ISO dates and UTC timestamps; validate enum codes and v1 limits (transaction/balance).
4. Validate referential integrity in memory: accounts → people/currencies; transactions → accounts; allocations → transactions; report exports → optional people/accounts/currencies; wallet settings → currency; header `walletId` equals `walletSettings.wallet_id`; `appSettings` shape is valid.
5. Validate uniqueness: person/account keys, transaction IDs, account `(person, kind, currency)`, allocation composite keys, idempotency keys/hashes.
6. Rebuild the active ledger graph and run `LedgerInvariants` validation on every account using checked arithmetic, including:
   - each repayment is fully allocated and each allocation is valid;
   - no allocation references a soft-deleted transaction;
   - obligation remaining non-negative;
   - cumulative per-date balances non-negative and within the account balance limit;
   - no cross-account/type/currency allocations;
   - all money values positive, within single-transaction limit, and all amounts/bounds checked.
7. Validate wallet settings/default currency (`LKR`), app settings, and report export references (including every exported PDF having immutable `model_json`). Reject a backup whose `roomSchemaVersion` is newer than the app's supported schema. Older schema versions may be transformed by the backup upgrader into the current backup model before validation.

Phase 2 — apply (single coordinated transaction):

1. Open `database.withTransaction { … }` and prepare the coordinated DataStore settings replacement.
2. `REPLACE_ALL` is the only restore mode in v1:
   - Delete live rows in reverse dependency order: `report_exports` → `repayment_allocations` → `transactions` → `accounts` → `people` → `wallet_settings` → unused currencies (or all currencies then reinsert seed/backup currencies). Respect FKs; no destructive cascade assumptions.
   - Insert in forward order: currencies → people → accounts → transactions → repayment_allocations → report_exports → wallet_settings. Use `ABORT` on conflict; never `REPLACE`/`IGNORE` during restore.
   - Preserve `wallet_id` exactly from the backup; never generate a new wallet ID.
   - Apply the validated `appSettings` (theme, language, WhatsApp preference, report preferences) as part of the same logical restore.
   - Use batched inserts for performance but keep the entire operation in one transaction.
3. Run post-insert invariant SQL checks (`PRAGMA foreign_key_check`, orphan checks, sum checks) and domain validation inside the transaction.
4. Insert a single aggregate `RESTORE` audit event with backup metadata (file hash, format/schema version, counts, source, and affected rows/IDs) inside the same transaction; update `wallet_settings.last_restore_at`. Preserve the backup's audit log plus this event.
5. Commit both Room and DataStore changes as one logical atomic restore. If either fails, rollback Room and restore the previous DataStore snapshot so neither takes effect. Because DataStore is outside Room's SQLite transaction, use a crash-safe restore journal/pending marker so an interrupted restore completes or reverts on next startup; never leave live ledger and settings half-restored.

Additional restore rules:

- Restore must not import `room_master_table` or Room identity hash from the backup; the database schema is managed by Room migrations, not by the backup payload.
- Preserve soft-deleted tombstones from the backup; a restored "deleted" transaction must not have active allocations (validated in Phase 1).
- Idempotency keys are restored as-is; replace mode clears live data first so collisions with existing wallet rows cannot occur. Merge restore is not supported and must be rejected with `BackupError.UnsupportedRestoreMode`.
- Restore with newer app/schema/format: refuse with a clear error; do not downgrade or silently drop fields.
- On very large backups, avoid holding large parsed object graphs and then writing twice if memory is constrained; consider a disposable staging SQLite file for Phase 1 validation, then import from staging in one transaction. For expected personal-finance sizes, in-memory validation is simpler and deterministic.

### 7.4 SQLite File Backup and Restore

For exact device migration/debugging:

- **Export**: create a consistent SQLite snapshot using `VACUUM INTO` where supported by the device SQLite version, or close all Room connections after a WAL checkpoint and copy the `.db` file (and ensure `-wal`/`-shm` are handled). Never copy only the main DB file while WAL has uncheckpointed writes. Record schema/user version, app version, and hash in a sidecar manifest.
- **Restore**: verify the file is a valid SQLite database for this app (`PRAGMA integrity_check`, expected application identity/tables, supported schema version). Close the Room database, keep a safety copy of the current DB, atomically replace the database file (remove stale `-wal`/`-shm`), reopen Room so migrations run if the file is older, then validate invariants. Reject files from newer schema versions.
- File restore replaces the entire database; it cannot merge. It is best kept as an internal/debug/device-transfer feature or clearly labeled "full replacement"; the user-facing restore path is the encrypted logical backup.
- No automatic cloud backup is implemented in v1. Disable/exclude the wallet database, WAL/shared-memory files, DataStore, and exports from unencrypted Android Auto Backup/cloud backup; any future cloud backup feature requires an explicit encrypted design and tested restore path.

### 7.5 Security and Privacy of Backups

Financial data, phone numbers, notes, and audit JSON are sensitive. Backup export is encrypted with authenticated encryption (for example AES-GCM) using a key derived from a user-supplied passphrase with a stored salt and a deliberately slow KDF appropriate for low-end Android devices. Store backups in app-private storage or SAF with explicit user consent. A SHA-256 checksum is integrity against corruption, not a substitute for authentication/encryption. The passphrase is required for both export and restore; there is no automatic cloud backup and no plaintext export path in v1. Expire temporary export files, never leave plaintext temporary files, and avoid logging payloads. Document backup retention and deletion behavior, including automatic safety backups created before restore.

---

## 8. Migrations

### 8.1 Room Configuration and Policy

- Configure `@Database(entities = [...], version = N, exportSchema = true)` with schema JSON committed under the Room schema directory (`schemas/…/N.json`). Never edit exported schema JSON by hand.
- Production builds must not use `fallbackToDestructiveMigration()` or its downgrade variant. Downgrades are unsupported: detect/refuse and instruct the user to update the app or restore a compatible backup.
- Maintain one `Migration(from, to)` path from every released version to the next, plus tests for every path to current. Simple additive changes may use Room `AutoMigration` only when the generated migration is inspected and covered by migration tests; complex constraint/index/table changes use explicit manual migrations.
- Migrations run before the database is considered open. Keep them deterministic, idempotent where practical, and wrapped in Room's migration transaction. Validate with `PRAGMA foreign_key_check` and `PRAGMA integrity_check` in tests and, for high-risk migrations, during upgrade diagnostics.
- Before a risky upgrade, recommend/trigger a logical backup if the app can access the old schema safely; never assume the user has one. Migration failure must leave the old database intact; do not catch and continue with a partially migrated DB.

### 8.2 Migration Patterns

Preferred, in order of safety:

1. **Add table** (`report_exports`, new feature tables) — create table + indices in the migration.
2. **Add nullable column or column with default** — additive; backfill in batches if needed; add index/constraint in same migration.
3. **Add index/unique index** — after checking duplicates; if duplicates exist, define deterministic remediation before creating the unique index.
4. **Backfill/transform data** — use explicit SQLite SQL or a `Migration` with `SupportSQLiteDatabase` support; perform all money transformations with integer arithmetic inside checked SQL/range guards; reject/flag values that overflow rather than wrapping.
5. **Rebuild table to change constraints/types/foreign keys** — create new table, copy data with column mapping, drop/recreate dependent objects and indices, rename; handle foreign key enforcement carefully inside one transaction. Test with populated data and `foreign_key_check`.
6. **Rename/replace enum/currency codes** — update stored codes and all queries/converters atomically; never reuse a code for different semantics.
7. **Deprecate columns** — stop writing first, keep nullable for a release, drop in a later migration with tests.

Specific policies:

- Never reinterpret existing minor-unit values when changing currency scale; either keep the old scale represented by stored history or write an explicit, tested conversion migration with an app-version gate.
- Never introduce floating point into a migration. If conversion between units is needed, do exact integer math and assert invariants.
- If triggers/views/CHECK hardening are used, recreate them in every migration that rebuilds/drops their tables and add behavior tests (Room schema validation does not fully represent triggers).
- Seed LKR currency (scale 2) and wallet settings in migration for existing installs; make seeds conflict-safe (`INSERT OR IGNORE` only for immutable catalog rows, never for financial data). DataStore app preferences are not migrated as Room rows.
- Keep migration code in versioned classes, not conditionals based on current code paths that may change later. Migrations must be self-contained and never depend on mutable current-domain defaults.

### 8.3 Schema Evolution Examples

- **v1 → v2**: add `report_exports` table and indices. Test fresh v2 install and upgrade v1→v2 with existing people/transactions/allocations.
- **v2 → v3**: add `transactions.idempotency_key`/`idempotency_hash` nullable columns + unique index; existing rows remain null; test duplicate-key behavior and backup compatibility.
- **v3 → v4**: add a new optional column such as `transactions.deleted_reason` or a settings field; backfill default values; verify old backups can still restore.
- **v4 → v5**: introduce a new constraint via table-rebuild migration; copy rows, recreate allocations FK/index, run invariant validation on a representative fixture, test failure rollback.

If the app already has a shipped schema when this design is adopted, establish its baseline as version `N` and write migrations from `N` rather than renumbering history.

### 8.4 Migration Testing

Every migration must have:

- an upgrade test from each previous version (and cumulative path) to current using `MigrationTestHelper` and exported schema JSON;
- data-preservation assertions for people, accounts, transactions (including 64-bit boundary amounts), allocations, soft-deleted tombstones, audit, and settings;
- constraint/index/trigger checks and `PRAGMA foreign_key_check` / `integrity_check`;
- domain invariant validation after migration (`LedgerInvariants`);
- fresh-install test from current schema and expected schema validation;
- backup/restore compatibility test across schema versions;
- explicit rejection test for unsupported downgrade/newer backup.

---

## 9. Essential Tests

All tests use injected deterministic `Clock`, date provider, and ID generator. Use in-memory Room databases for fast DAO/domain tests, temporary files for backup/migration/SQLite-snapshot tests, and real instrumented tests on at least one emulator/device API level.

### 9.1 Money and Checked Arithmetic (JVM unit tests)

- Parse/format round-trip for scale 2 (LKR), plus generic catalog scale 0/3 formatter coverage where retained; reject negative, zero (for transaction amounts), blank, non-numeric, extra decimals, oversized values.
- `Long.MAX_VALUE` parsing/sum overflow returns `AmountOverflow`, never wraps; distinguish `Long.MIN_VALUE` from valid positive money.
- `addExact`/`subtractExact`/`multiplyExact` wrappers throw/map correctly; balance fold rejects overflow.
- Formatting uses exact integer/BigDecimal output, including locale grouping; test Unicode/currency symbols and no Double path.
- Property-based test: random amounts and scales round-trip through parse/format/backup string without loss.
- v1 limits and currency: reject non-LKR; accept exact maximum transaction `9,999,999,999` minor units and reject +1; accept exact maximum account balance `99,999,999,999` minor units and reject +1.

### 9.2 Ledger Rules (pure JVM domain tests)

- Four-type matrix: LEND/RECEIVE_REPAYMENT affect only TO_BE_RECEIVED; BORROW/PAY_REPAYMENT affect only TO_BE_PAID; wrong type/account rejected.
- Independent sides: same person owes and is owed simultaneously; balances remain gross; no automatic netting.
- Partial repayment: one repayment against part of one obligation; multiple repayments against one obligation; repayment split across multiple obligations; FIFO deterministic order.
- Overpayment prevention: repayment exceeds obligation remaining; repayment exceeds total eligible capacity; cross-account/person/currency allocation rejected; unallocated repayment rejected; zero allocation rejected.
- Backdating: earlier obligation allowed; past dates before account/person creation allowed; earlier repayment rejected when no eligible capacity; same-day obligation/repayment allowed with obligations ordered before repayments so running balance never shows a misleading negative; moving obligation after allocated repayment rejected; moving repayment before allocated obligation rejected; adding backdated entries respects historical capacity.
- Same-day ordering: deterministic obligation-before-repayment ordering yields non-negative running balances; derived net display per person/wallet includes archived people.
- Account close: closing a zero-balance account succeeds; closing an account with outstanding balance is rejected with `AccountHasOutstandingBalance`.
- Edit rules: amount/date/note updates; lowering obligation below allocated sum rejected; repayment amount change requires matching allocation plan; allocation replacement atomic; immutable type/account changes rejected; LKR/limit validation enforced.
- Delete rules: every person/transaction delete requires explicit confirmation; delete repayment removes allocations and restores capacity; delete unused obligation succeeds; delete allocated obligation blocked without valid reallocation; delete obligation with valid reallocation succeeds; deleted rows excluded from balances; one aggregate audit snapshot contains before/after and every affected transaction/allocation ID.
- Archive/closed-account rules; person hard-delete blocked when history exists; archived people's balances included in wallet-wide totals.

### 9.3 Room DAO / Repository Instrumented Tests

- Entity constraints: FK rejects orphan account/transaction/allocation; unique account natural key; unique idempotency key; composite allocation PK prevents duplicate pair; positive-amount check/validation; version/required fields.
- Repository create for all four types writes transaction + allocations + exactly one aggregate audit event atomically; forced failure after transaction insert leaves no transaction, allocation, or audit row; aggregate audit lists every affected transaction/allocation ID.
- Destructive delete without explicit confirmation is rejected; close account with outstanding balance rejected; closing zero-balance account succeeds.
- Limits/currency: amount above max, balance above max, and non-LKR currency are rejected and leave DB unchanged.
- Every mutation command (create/edit/delete/restore) writes exactly one aggregate audit row, never one per child allocation.
- Idempotent retry returns same transaction; same key with different payload returns `IdempotencyConflict`.
- Optimistic concurrency: stale `expectedVersion` edit/delete returns `VersionConflict` and does not modify data.
- Concurrent coroutine test (real file/in-memory DB): two simultaneous full repayments against one obligation; at most one succeeds and final remaining is non-negative; concurrent edits serialized.
- Soft-delete queries exclude deleted rows; audit/history queries find them; `Flow` emits updated balances after commit and not mid-transaction.
- `validateAccount` catches manually corrupted rows (if injected in test) such as allocation to wrong type/account/date, over-allocation, missing repayment allocation, allocation to deleted transaction.

### 9.4 Report/PDF Data Tests

- Golden fixture with multiple people, both account sides, partial/split repayments, backdated rows, soft-deleted row, archived person. (v1 uses LKR only.)
- As-of boundary tests: `fromDate`/`asOfDate` inclusive/exclusive boundaries; opening balance before `fromDate`; running balance equals direct computed balance at every line; closing equals direct as-of balance.
- Deterministic ordering for same-day rows: obligations before repayments, then `(recorded_at, id)` tie-break; running balance is never negative on same-day rows.
- Deleted transactions excluded by default; audit/voided report includes them with status; person/account/currency filters.
- Reports show separate gross receivable/payable balances and derived net per person and wallet-wide; no netting replaces gross ledgers; archived people included in wallet-wide totals; per-currency separation; zero/negative/overflow checks.
- v1 required report types: individual person statement, separate To Be Received and To Be Paid reports, and all-people summary; `report_exports.model_json` is required and immutable for every exported PDF.
- Snapshot consistency: blocking writer or concurrent update during report model build cannot produce mismatched totals.
- PDF formatter/golden test: minor-unit formatting for LKR scale 2 (plus catalog scale boundaries where retained), locale grouping, long names/notes, Unicode font/escaping, pagination; exact reproduction from stored immutable `model_json` snapshots.

### 9.5 Backup/Restore Tests

- Full round-trip export → restore (REPLACE_ALL) of passphrase-encrypted fixture containing all tables, soft-deleted rows, audit, extreme valid LKR amounts, Unicode, idempotency metadata, wallet settings, DataStore app settings, report immutable model snapshots; ISO dates/UTC timestamps/canonical SHA-256 preserved; `wallet_id` preserved exactly; restored canonical model equals original and invariants pass.
- Automated safety backup is created before any live delete during REPLACE_ALL; safety-backup failure aborts restore without changing live data.
- Restore atomicity: failure injection mid-restore (constraint failure/insert exception/DataStore failure) rolls back Room and reverts DataStore settings completely; original data and settings intact; no partial reset; crash-recovery journal leaves no half-restored state.
- Checksum/canonical JSON tampering, invalid JSON, unsupported newer format/schema, wrong counts, duplicate IDs, orphan FKs, non-LKR currency, amounts/balances over v1 limits, wrong currency scale, over-allocated obligation, unallocated repayment, allocation to deleted transaction, cross-account allocation: each rejected before live writes; original DB unchanged.
- Wrong passphrase/authentication failure rejected; plaintext/unencrypted backup rejected; missing immutable `model_json` rejected.
- Merge restore attempt rejected in v1 with `UnsupportedRestoreMode`; restore is replace-only.
- Old backup format/schema upgrader tests; restore of backup with missing external PDF reports reports missing files without failing ledger restore.
- SQLite file snapshot tests: WAL checkpoint/consistency, file restore with migration, newer-schema rejection, stale `-wal` cleanup (if implemented); no automatic cloud backup.
- Export during concurrent writes yields a consistent snapshot (no torn ledger); export includes DataStore settings and is encrypted with a user passphrase.

### 9.6 Property-Based / Fuzz Tests

- Generate random sequences of valid creates, edits, backdated entries, partial/split repayments, deletes, reallocations, and close attempts. After each operation assert all `LedgerInvariants`, currency/limit rules, checked arithmetic success/typed error, and deterministic report totals.
- Generate invalid allocation/amount/date combinations and assert they are rejected without mutation.
- Randomly export and restore valid models and assert canonical equality and invariant preservation.

### 9.7 Migration Tests

- Upgrade from every historical schema version to current with populated data; assert counts, amounts (including boundary values), timestamps/dates, allocations, audit, settings preserved.
- Verify all constraints, indices, and triggers/views after migration; `PRAGMA foreign_key_check`, `PRAGMA integrity_check`; Room schema validation passes against exported current schema.
- Verify downgrade/newer-schema is refused cleanly; fresh install matches expected schema; backup→upgrade→restore path works.

### 9.8 Test Fixtures and CI Gates

- Deterministic fixtures/builders for money, dates, IDs (UUIDv4), people, accounts, obligations, repayments, allocations, backups, and DataStore app settings.
- CI must run JVM unit/property tests, instrumentation tests (Room/DAO/repository/report/migration), and static checks that production config does not enable destructive migrations.
- Include a performance smoke test/benchmark for a large account (e.g., thousands of transactions) to measure `validateAccount` and export/restore; set a threshold/alert rather than assuming scale.

---

## 10. Risks and Mitigations

| # | Risk | Impact | Mitigation |
| --- | --- | --- | --- |
| R1 | Cross-table ledger invariants (allocation sums, type/account match, date ordering, active references) cannot all be expressed as simple Room annotations. Direct SQL, restore bugs, or future code could bypass validation. | Corrupt balances/overpayment. | Single write facade; validate inside every write transaction; validate Phase 1 on restore; DB constraints for what Room supports; optional triggers recreated in migrations; invariant tests/property tests; never expose raw write DAOs to UI. |
| R2 | SQL aggregates or Kotlin sums can overflow 64-bit minor units; SQLite type coercion can differ if real values ever enter. | Wrong balances or crashes; silent corruption. | Integer-only columns/expressions; checked Kotlin arithmetic for critical folds; SQL `SUM` only over integers and not `TOTAL()`; overflow error tests; enforce fixed v1 LKR limits (max transaction 9,999,999,999 minor units; max account balance 99,999,999,999 minor units); never store/derive money from doubles. |
| R3 | `validateAccount` replay cost grows with account history; running it on every write can cause UI jank/long write locks on large ledgers. | Slow edits/reports; blocked writers; ANR. | Indexed pre-checks plus replay for affected account; background dispatcher; benchmark at realistic scale; revisit with derived snapshots/materialized balance cache only if rebuilt in same transaction and verifiable. Long transactions avoided. |
| R4 | Backdated edits/deletions can invalidate historical allocations or alter already-issued reports. | Rejected edits confuse users; previously issued PDFs differ from current data. | Explicit allocation plan errors with available capacity; atomic revalidation; immutable `model_json` snapshot stored for every exported PDF; clear "as of/current" semantics. |
| R5 | Soft delete vs privacy/hard-delete expectations and audit PII retention; accidental destructive deletion. | Regulatory/privacy concerns; audit bloat; accidental data loss. | Default soft delete with explicit confirmation before person/transaction deletion; documented retention; explicit purge/export policy; encrypted backups; avoid logging PII; decide retention period; purge only via audited maintenance with backup considerations. |
| R6 | Concurrency and offline retries: double taps, concurrent repays, stale edits, clock skew, Room nested transaction misuse. | Duplicate transactions, lost edits, overpayment. | Single-writer Room transactions; idempotency key + hash; optimistic version predicates; `withTransaction` at service boundary; injected clock; concurrent tests; no validation outside transaction. |
| R7 | Migration failure or destructive fallback bricks the app; schema export/triggers/constraints drift. | Data loss/inability to open DB. | Export schemas in VCS; forward-only explicit migrations; no production destructive fallback; migration tests from every version; validate constraints/triggers; pre-migration backup guidance; rollback on failure. |
| R8 | Backup format/schema mismatch, partial restore, tampered/invalid data, missing PDF files, huge backup memory/ANR. | Data loss or invalid ledger after restore. | Versioned backup format; canonical JSON SHA-256; passphrase-encrypted export; full Phase 1 invariant validation; automatic safety backup before replace; single coordinated atomic transaction with crash-safe DataStore journal; replace-only in v1; reject merge/newer versions; streaming export; test failure injection/tamper. |
| R9 | File backup copied while WAL is uncheckpointed or DB open; restore leaves stale WAL/SHM. | Corrupt/incomplete snapshot. | Use `VACUUM INTO` or checkpoint+close before copy; verify SQLite header/`integrity_check`; atomic replace and remove WAL/SHM; test file restore/migration. Prefer logical backup for user flow. |
| R10 | Multi-currency display/aggregation mistakes (summing currencies, wrong scale, locale rounding). | Misleading PDFs/balances. | v1 supports LKR only (scale 2); per-account currency isolation retained; no FX; report models separate by currency/side; exact integer/BigDecimal formatting; golden tests. |
| R11 | Date/timezone bugs: storing dates as UTC instants shifts calendar dates; device timezone changes alter reports. | Transactions on wrong day; wrong backdating. | Store `effective_date` as epoch day chosen by user; store timestamps separately UTC; format dates in configured report timezone; injected date provider; date boundary tests. |
| R12 | ID/order assumptions in backups/sync (clock skew, merge collisions). | Nondeterministic ordering or conflicts. | App-generated UUIDv4 IDs only in v1; ordering tie-breaks on obligations-before-repayments then recorded_at+id; date-level accounting; no merge restore; future sync needs tombstones/version vectors (not in v1). |
| R13 | Report generation inside a long read transaction or formatting from `Long` naively (`Long` as rupees → `Double`). | Lock contention, wrong PDF amounts. | Build immutable report model in short snapshot transaction; render outside; central exact formatter; snapshot tests. |
| R14 | Android Auto Backup/cloud backup or logs leak financial data. | Privacy/security breach. | App-managed passphrase-encrypted backups; no automatic cloud backup in v1; exclude sensitive DB/WAL/DataStore from unencrypted auto backup; redact logs; SAF/app-private temp cleanup. |
| R15 | Trigger/check hardening added in callbacks can disappear on table rebuild/migration, giving false sense of enforcement. | Constraint gaps after upgrade. | Treat repository validation as authoritative; if triggers are used, recreate in every migration and test behavior; migration schema tests. |
| R16 | App preferences live in Android DataStore outside the Room SQLite transaction, risking a half-restored wallet/settings state during restore. | Ledger restored with stale or partial settings (theme/language/WhatsApp/report preferences). | Validate settings in Phase 1; restore Room + DataStore as one coordinated operation with crash-safe journal/pending marker and rollback of prior DataStore snapshot on failure. |

---

## 11. Decision Register (Resolved for v1; Historical Open Decisions)

The table is retained as the decision register. All D1–D18 are resolved for v1 by §13–§14; rows whose earlier wording was stale or superseded (including D3–D6, D8, D10–D12, D17) are updated below to the resolved baseline, so no open-decision wording remains for implementation.

| # | Decision | Recommended default / resolved v1 baseline | Why it matters |
| --- | --- | --- | --- |
| D1 | Should overpayment/advance credit ever be allowed (person pays more than owed, creating a credit/negative receivable)? | **No** — reject overpayment; no unallocated repayments. If later desired, model an explicit credit/advance feature and migration, not negative amounts. | Defines ledger invariants, UI, and allocation schema; current design enforces strict prevention. |
| D2 | Naming/labels of the four types and whether "received/paid" are strictly repayments. | Canonical codes in §2.2; localize UI labels. Reject generic income/expense interpretation. | Prevents domain ambiguity and enum churn. |
| D3 | Should TO BE RECEIVED and TO BE PAID be netted for display or settlement? | **Resolved (§14.6):** Keep separate gross ledgers; show clearly labeled derived net per person and wallet-wide (TO_BE_RECEIVED − TO_BE_PAID) for display/reporting only; no DB/settlement netting; include archived people in wallet totals. | Netting changes balances/report semantics and requires settlement transactions. |
| D4 | Multi-currency support: single wallet currency vs per-person multi-currency; FX conversion? | **Resolved (§14.4):** LKR only in v1 (scale 2); no FX or other currencies; never sum across currencies. Future currency support requires an explicit design/migration. | Affects accounts uniqueness, reporting, and money precision. |
| D5 | Default currency, supported currency scales, max transaction/aggregate limits, rounding/format rules. | **Resolved (§13, §14.4):** LKR only (scale 2); maximum single transaction Rs 99,999,999.99 (`9,999,999,999` minor units); maximum outstanding balance per account Rs 999,999,999.99 (`99,999,999,999` minor units); reject silent rounding and extra fractional digits; enforce checked 64-bit arithmetic. | Needed for input validation/PDF formatting and overflow headroom. |
| D6 | Backdating policy: allow future dates? minimum date (before person/account creation)? same-day ordering? | **Resolved (§14.7, §14.8):** Reject future dates by default (`allow_future_dated=0`); allow any past date including before account/person creation; date-level buckets and same-day eligibility; deterministic ordering with obligations before repayments on the same date to keep running balances non-negative. | Affects validation UX and chronology. Add `effective_time` only if intra-day ordering is truly required. |
| D7 | Are `type`, `person`, and account structural fields editable after creation? | Immutable; delete+recreate for changes. | Determines conversion/reallocation complexity and audit semantics. |
| D8 | Delete/mutation policy: soft delete only vs restore deleted rows; obligation deletion auto-reallocate vs block; person archive vs delete; audit retention/GDPR purge. | **Resolved (§14.1):** Soft delete + audit; explicit confirmation before destructive person/transaction deletion; block allocated-obligation delete without plan; archive people with history; define retention before purge. | Affects schema tombstone handling, reports, and privacy compliance. |
| D9 | Allocation UX: mandatory explicit splits vs automatic FIFO with optional override; which strategy is default; how edits propose reallocation. | Explicit stored allocations; FIFO proposal by default; user can edit split before save. | Affects repository command API and PDF detail. |
| D10 | Report reproducibility: store immutable `model_json` for every export? Which reports include deleted/voided rows? Include zero-balance people? Report timezone/locale? | **Resolved (§14.2, §14.12):** Store an immutable `model_json` snapshot for every exported PDF; exclude deleted/voided rows from default financial reports; include only nonzero people in default summary rows while wallet totals include archived people; audit/voided report is opt-in; include person statements, separate To Be Received and To Be Paid reports, and all-people summary. | Affects storage growth, report_exports schema usage, and historical accuracy. |
| D11 | Backup transport/format: is JSON primary and file copy debug-only? Merge mode needed? Which tables (audit/report snapshots) included? Automatic cloud backup? Encryption/key recovery? | **Resolved (§14.5, §14.10, §14.11):** Encrypted passphrase-protected logical JSON is primary and replace-only in v1 (no merge restore); include active rows + tombstones + audit + report metadata/immutable snapshots + wallet settings + DataStore app settings + currencies (LKR); ISO dates, UTC timestamps, canonical JSON SHA-256; preserve `wallet_id`; no automatic cloud backup; SQLite file snapshot internal/debug only. | Affects format, security, restore UX, and data-loss recovery. |
| D12 | Multi-device/sync plans: IDs (UUIDv4 vs UUIDv7/ULID), device identity, conflict resolution, tombstones retention. | **Resolved (§14.3):** App-generated UUIDv4 IDs only; single-device offline operation in v1; preserve tombstones; add sync design separately. | ID format and tombstone policy affect future merge/sync and backup collisions. |
| D13 | Performance/scale target and whether to materialize derived balances/report summaries. | Keep derived source of truth; targeted benchmarks; add transactionally maintained cache only if measurements justify. | Full-account replay/correctness strategy depends on expected data sizes. |
| D14 | Authentication/actor model for audit (`actor`, device/user profile) and whether audit is user-visible. | Single local profile/device actor; audit internal unless audit report requested. | Affects audit schema/security and screen design. |
| D15 | Person/account hard-delete maintenance, data export/erasure, and backup implications. | No hard delete by default; hard delete of an empty person requires explicit confirmation; explicit maintenance purge with warnings/audit and backup rotation. | Privacy/regulatory and referential integrity decisions. |
| D16 | Whether triggers/views are adopted for DB hardening vs repository-only validation. | Repository validation authoritative; optional triggers only if team commits to migration/test maintenance. | Affects schema migration complexity and defense-in-depth. |
| D17 | Exact PDF templates/content (allocation detail, page headers, signatures, report numbering, currency/locale display). | **Resolved (§14.12):** Include person statements, separate To Be Received and To Be Paid reports, and all-people summary; clear as-of/from dates, type legend, allocation detail, generated timestamp, page numbers; store immutable `model_json` per export; no signature in v1. | Affects report data model/rendering and tests. |
| D18 | Whether to support reversal transactions/refunds distinct from edit/delete, and handling of future settlement/netting operations. | No hidden reversal type in v1; use audited edit/delete with soft-delete history. | Adding a fifth transaction type requires explicit domain/migration change. |

---

## 12. Implementation Checklist (Acceptance Criteria)

The architecture is satisfied when:

- [ ] Room database exports schema JSON and has entities/indices/FKs matching §3; IDs are app-generated UUIDv4.
- [ ] Four transaction types map exactly to separate account sides and balance formulas; v1 accepts LKR only and enforces transaction/account limits.
- [ ] All money is `Long` minor units; no floating-point money paths; checked arithmetic wrappers cover all folds/parses; max transaction Rs 99,999,999.99 and max account balance Rs 999,999,999.99 enforced.
- [ ] Every repayment has explicit allocations summing to its amount; obligation remaining is derived and never negative.
- [ ] Overpayment is rejected atomically at obligation, date, account, and currency boundaries.
- [ ] Backdated create/edit/delete (including dates before account creation) revalidates affected account invariants inside the same transaction; accounts with outstanding balance cannot be closed.
- [ ] Same-day display/report/running balances order obligations before repayments deterministically and never show misleading negative intermediate balances.
- [ ] Edit/delete are audited, soft-deleted rows excluded from active queries/reports, version conflicts rejected, and idempotency handling tested; destructive person/transaction deletion requires explicit confirmation.
- [ ] Every write command writes exactly one aggregate audit event (including every affected transaction and allocation ID) in the same transaction.
- [ ] No multi-row mutation can partially commit; validation and writes share one transaction.
- [ ] Report models are immutable, consistent snapshots built inside a read transaction; PDF rendering formats exact minor units outside transactions; every exported PDF stores immutable `model_json`.
- [ ] Reports show separate gross To Be Received and To Be Paid balances plus derived net per person and wallet-wide; archived people's balances are included in wallet-wide totals; exported report set includes person statements, separate To Be Received and To Be Paid reports, and all-people summary.
- [ ] Settings: theme, language, WhatsApp preference (default OFF), and report preferences are stored in Android DataStore and included in backups.
- [ ] Logical backup validates fully before an all-or-nothing replace-only restore; automatic safety backup is created before REPLACE_ALL; backup uses ISO dates, UTC timestamps, canonical JSON SHA-256; preserves `wallet_id`; export is encrypted with a user passphrase; no merge restore and no automatic cloud backup.
- [ ] File backup/restore guidance is implemented safely and remains internal/debug/device-transfer only.
- [ ] Migrations are forward-only, exported, non-destructive, and tested from every version with data preservation and invariant checks.
- [ ] Essential tests in §9 exist and run in CI, including property/concurrency/migration/backup tests.
- [ ] Risks in §10 are accepted/mitigated and decisions in §11/§13/§14 are recorded and resolved.

---

## 13. Owner-Confirmed Decisions for HAALA WALLET v1

This section records the owner-confirmed resolutions for v1. The original unresolved-decisions table in §11 is retained as the historical decision register, with superseded rows updated to resolved wording; all decisions D1–D18 are resolved here using the approved defaults and the confirmed v1 constraints below, and are further refined by the approved implementation addendum in §14. All previously approved D1–D18 ledger rules remain in force.

### 13.1 Confirmed v1 Constraints

- **Supported wallet currency:** `LKR` only in v1 (ISO 4217, scale 2). `wallet_settings.default_currency_code` is seeded/configured to `LKR`; the §7.1 illustrative JSON uses `LKR` as well. Other currencies and FX are out of scope for v1.
- **Separate ledgers:** `TO_BE_RECEIVED` and `TO_BE_PAID` remain two separate gross ledgers. The same person may have both receivable and payable accounts; a person in one ledger is not excluded from the other. Both gross balances are always shown.
- **Overall balance:** `Overall balance = closing TO_BE_RECEIVED − closing TO_BE_PAID`. This is a derived display/reporting value only, shown per person and wallet-wide (v1 currency: `LKR`), and never stored as a ledger value or used for allocation/settlement. It does not replace or net the underlying gross ledgers. Cross-currency aggregation remains prohibited. Wallet-wide totals include archived people's outstanding balances.
- **Account closure:** An account with an outstanding balance cannot be closed; closing requires derived closing balance zero.
- **Transaction types:** Exactly four transaction types: `LEND`, `RECEIVE_REPAYMENT`, `BORROW`, `PAY_REPAYMENT`. No fifth type, reversal type, or settlement type is added in v1.
- **Operation mode:** Offline-first, single-device operation for v1. There is no multi-device sync, cloud sync, or multi-user login in v1.

### 13.2 Resolution of D1–D18

All decisions below are **Resolved** for HAALA WALLET v1.

| ID | Decision area | Owner-confirmed v1 resolution | Status |
| --- | --- | --- | --- |
| D1 | Overpayment / advance credit | Reject overpayment and unallocated repayments; no credit/advance balance is supported. Any future credit feature requires an explicit model and migration, never negative amounts. | Resolved |
| D2 | Type naming and semantics | Fix the canonical codes `LEND`, `RECEIVE_REPAYMENT`, `BORROW`, `PAY_REPAYMENT`; "received" and "paid" are strictly repayments, not generic income/expense. UI labels may be localized without changing stored codes. | Resolved |
| D3 | Netting / offsetting | Keep `TO_BE_RECEIVED` and `TO_BE_PAID` as separate gross ledgers with no database or settlement netting; allow the same person in both ledgers. Show derived net (`closing TO_BE_RECEIVED − closing TO_BE_PAID`) per person and wallet-wide for display/reporting only (v1: `LKR`), including archived people in wallet totals; never replace the gross ledgers. | Resolved |
| D4 | Multi-currency / FX | `LKR` only in v1 (scale 2); no FX conversion or other currencies. Per-account currency isolation remains in the schema for future migrations; never sum across currencies. FX requires an explicit rate model in a future design. | Resolved |
| D5 | Default currency, scales, limits, rounding | **Resolved (§14.4):** `LKR` only (ISO 4217; scale 2); reject silent rounding and extra fractional digits; maximum single transaction Rs 99,999,999.99 (`9,999,999,999` minor units); maximum outstanding balance per account Rs 999,999,999.99 (`99,999,999,999` minor units); enforce with checked 64-bit arithmetic. | Resolved |
| D6 | Backdating policy | Reject future dates by default (`allow_future_dated = 0`); allow any past date, including dates before account/person creation. Use date-level buckets with same-day eligibility; deterministic ordering is obligations before repayments on the same date, then `(recorded_at, id)` so running balances do not show misleading negative intermediates; do not add `effective_time` in v1. Closing requires zero balance. | Resolved |
| D7 | Editability of type, person, and account structure | `type`, `person_id`, and account structural fields (`person_id`, `kind`, `currency_code`) are immutable after creation. Changes require an audited delete-and-recreate; no in-place type conversion. | Resolved |
| D8 | Delete, mutation, and retention | Soft delete with aggregate audit is the default; explicit confirmation is required before destructive person/transaction deletion; before `REPLACE_ALL` restore an automatic safety backup is created. Allocated-obligation deletion is blocked unless a valid reallocation plan is supplied; people with history are archived/soft-deleted; restoring deleted transactions is not in v1; define audit retention before any purge. | Resolved |
| D9 | Allocation UX | Allocations are always persisted explicitly. Default proposal is deterministic FIFO (oldest eligible obligation first by `(effective_date, recorded_at, id)`); the user may edit the split before saving; edits use the same allocation/reallocation contract and validation. | Resolved |
| D10 | Reports and reproducibility | Default financial reports exclude deleted/voided rows; the default all-people summary includes only people with nonzero balance rows while wallet-wide totals include archived people's outstanding balances; audit/voided reports are explicit opt-in. Every exported PDF stores an immutable `report_exports.model_json` snapshot for exact reproduction; v1 reports include person statements, separate To Be Received and To Be Paid reports, and all-people summary. Format report dates in the configured report locale/timezone and store timestamps in UTC. | Resolved |
| D11 | Backup and restore | Logical JSON is the primary user-facing backup, replace-only in v1 (`REPLACE_ALL` only; no merge restore). Encrypted export protected by a user passphrase; no automatic cloud backup. Include active rows, tombstones, audit, report metadata/immutable snapshots, `wallet_settings`, DataStore app settings (theme/language/WhatsApp/report preferences), and `currencies` (LKR). Use ISO dates, UTC timestamps, canonical JSON SHA-256, and preserve `wallet_id` on restore. Restore is atomic (including settings) and creates an automatic safety backup before replacing live data. SQLite file snapshot remains internal/debug/device-transfer only. | Resolved |
| D12 | Multi-device, sync, and IDs | Offline-first, single-device operation for v1: no multi-device sync or conflict resolution yet. Use app-generated UUIDv4 IDs only (no ULID/UUIDv7 in v1); preserve tombstones; design sync separately later. | Resolved |
| D13 | Performance, scale, and derived balances | Transactions remain the source of truth with derived balances; benchmark realistic personal-finance scale for validation, export, and restore. Add a materialized balance/report cache only if measurements justify it and it is transactionally maintained and verified. | Resolved |
| D14 | Authentication and audit actor | Single local profile/device actor; no login or multi-user authentication in v1. The audit `actor` records this local device/profile identifier; audit remains internal unless an audit report is requested. | Resolved |
| D15 | Hard delete, data export, and erasure | No hard delete by default; hard delete only for empty people with no history. Any maintenance purge is explicit, warned, audited, and followed by backup rotation; logical backup supports user data export. | Resolved |
| D16 | Triggers and views hardening | Repository/domain validation is authoritative; use Room/SQLite constraints for additional hardening where supported. Triggers/views are not required in v1 and are optional only if the team commits to recreating and testing them in every migration. | Resolved |
| D17 | PDF templates and content | PDFs include person statements, separate To Be Received and To Be Paid reports, and an all-people summary, with clear as-of/from dates, person/account identification, currency/scale, four-type legend, repayment allocation detail, generated timestamp, and page numbers; no signature in v1. Every exported PDF stores an immutable `report_exports.model_json` snapshot and is identified by its `report_exports.id`. | Resolved |
| D18 | Reversal, refund, and settlement types | No hidden reversal/refund type and no fifth transaction type in v1; corrections use audited edit or soft delete with retained history. Future reversal or settlement/netting operations require an explicit domain and schema migration. | Resolved |

---

## 14. Approved Implementation Decisions Addendum (v1)

This section records the 12 newly approved implementation decisions for HAALA WALLET v1 and reconciles them with §1–§13. Where earlier wording was less specific or stale, the updated sections and this addendum form one consistent implementation baseline. All previously approved D1–D18 ledger rules in §13 are preserved; the four transaction types, separate gross ledgers, no-overpayment rule, derived balances, integer minor units, checked arithmetic, and atomic write rules remain unchanged. Overall net balance is a derived display/report value only.

### 14.1 Destructive deletion confirmation, safety backup, and atomic restore

- Every destructive person or transaction deletion (including soft delete) requires explicit user confirmation; commands without confirmation are rejected with `ConfirmationRequired` (§5.2, §5.6, §5.9).
- Before any `REPLACE_ALL` restore touches live data, the app automatically creates an encrypted safety backup of the current wallet (including DataStore app settings). If the safety backup fails, restore aborts with live data unchanged (§7.3).
- Restore is atomic across Room and Android DataStore: if any validation, Room write, or settings write fails, neither the ledger nor settings changes; a crash-safe restore journal prevents half-restored state (§7.3, §9.5, R8, R16).

### 14.2 Immutable PDF model snapshots

Every exported PDF stores an immutable `report_exports.model_json` snapshot of the complete report model, written atomically with the export metadata and never updated. This makes every exported PDF reproducible. `model_json` is `NOT NULL`; there is no optional or open "snapshot mode" (§3.9, §6.3, §6.4, §9.4).

### 14.3 App-generated UUIDv4 IDs

All primary keys are app-generated UUIDv4 `TEXT` identifiers in canonical lowercase hyphenated form. ULID and UUIDv7 are not used in v1; backups preserve IDs exactly (§3.1, D12).

### 14.4 Currency and limits (LKR only)

v1 supports LKR only (scale 2). Limits are enforced with checked arithmetic on create, edit, validation, and restore:

- Maximum single transaction: Rs 99,999,999.99 = `9,999,999,999` minor units.
- Maximum outstanding/cumulative balance per account (at every effective date and at present): Rs 999,999,999.99 = `99,999,999,999` minor units.

Non-LKR currencies are rejected with `CurrencyNotSupported`; limit violations return `TransactionLimitExceeded` or `BalanceLimitExceeded` without modifying data (§3.2, §4.1, §4.5, §5.4, §7.1, §7.3).

### 14.5 Android DataStore settings and backup inclusion

Theme, language, WhatsApp sharing preference (default OFF), and report preferences are stored in Android DataStore, not in Room (`wallet_settings` holds wallet identity and ledger-domain configuration only). All these preferences are included in every logical backup as `appSettings`, restored atomically with wallet data, and covered by backup validation and tests (§3.8, §3.10, §7.1, §7.3, §9.5).

### 14.6 Gross ledgers and derived net balances

Both separate ledger balances and derived net balances are shown per person and wallet-wide. Net balance = closing `TO_BE_RECEIVED` minus closing `TO_BE_PAID` (per currency; LKR in v1). Net is a derived display/report value only: it is never stored as a ledger value, never used for allocation or settlement, and never replaces or nets away the two gross ledgers. Wallet-wide totals include the outstanding balances of archived people (§2.3, §6.1–§6.3, §13.1).

### 14.7 Past-dating and account closure

Past-dated transactions are allowed, including effective dates before the account was created or before the person existed; `opened_on` does not restrict `effective_date`. An account with any outstanding balance cannot be closed; closing requires a derived closing balance of zero and otherwise fails with `AccountHasOutstandingBalance` (§2.5, §3.4, §5.5, §5.7).

### 14.8 Deterministic same-day ordering

For same-day display, statements, and running balances, obligations (`LEND`, `BORROW`) sort before repayments (`RECEIVE_REPAYMENT`, `PAY_REPAYMENT`) to avoid misleading negative intermediate balances. Deterministic order is `(effective_date, same_day_order, recorded_at, id)`, with obligations before repayments and `(recorded_at, id)` as the tie-break within each group. Validation replay uses the same order (§2.5, §5.4, §6.1, §6.3).

### 14.9 One aggregate audit event per command

Each successful write command records exactly one aggregate audit event in the same database transaction as its ledger changes. The event includes every affected transaction ID and allocation ID (plus before/after state as applicable) and the command `correlation_id`. Failed commands write nothing; per-row audit writes are not used (§2.6, §3.7, §5.3, §5.5, §5.6).

### 14.10 Backup date/time and checksum conventions; preserve wallet_id

Logical backups use ISO `YYYY-MM-DD` dates, UTC ISO-8601 timestamps with `Z`, and a SHA-256 checksum over canonical JSON (stable key order, UTF-8, no insignificant whitespace). `wallet_id` is validated against the header and preserved exactly during restore; restore never generates a new wallet ID. Backup includes `wallet_settings`, `currencies` (LKR), and DataStore `appSettings` (§7.1, §7.3).

### 14.11 Replace-only encrypted restore; no merge; no automatic cloud backup

Restore is replace-only (`REPLACE_ALL`) in v1. Merge restore is unsupported and rejected. Exports are encrypted and protected by a user passphrase; restore requires the passphrase. There is no automatic cloud backup in v1; the SQLite file snapshot remains internal/debug/device-transfer only (§7.3–§7.5, §1.2, D11).

### 14.12 PDF report set

PDF reports include individual person statements, separate To Be Received and To Be Paid reports, and an all-people summary (with account statement and audit report available as specified). Reports show separate gross ledger balances and clearly labeled derived net balances per person and wallet-wide, include archived people's outstanding balances in wallet-wide totals, and store immutable `model_json` for every exported PDF (§3.9, §6.2–§6.4, D17).

### 14.13 Reconciliation notes

The following stale statements were reconciled in place: §7.1's default currency example changed from `INR` to `LKR`; §3.9's open wording about `model_json` and §11's open wording for D5, D10, and D12 were resolved; optional merge restore wording in §7.3/§9.5/§11/§13 was replaced with replace-only v1 behavior; §5.6/§7.3 now require deletion confirmation and automatic pre-restore safety backup; §2.5/§5.4/§6.1/§6.3 use obligation-before-repayment same-day ordering; and the prior "practical maximum to be set" wording was replaced with fixed LKR limits. No previously approved D1–D18 ledger rule was changed.

---

*End of document.*
