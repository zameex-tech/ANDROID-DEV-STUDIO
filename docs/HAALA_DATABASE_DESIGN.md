# HAALA WALLET — Room Database Architecture

| Field | Value |
| --- | --- |
| Status | Proposed architecture |
| Scope | Local Android Room/SQLite database, domain write/read model, backup, migrations, tests |
| Assumption | Greenfield schema (no existing app database in this repository) |
| Storage | SQLite via AndroidX Room, 64-bit integer minor-unit money |
| Out of scope | Application source code, UI implementation, cloud sync backend, FX conversion |

This document is the source of truth for the HAALA WALLET persistence layer. It defines entities, invariants, write paths, reporting data, backup/restore, migrations, tests, risks, and open decisions. It does not create or modify application source files.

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
- Make remaining product/technical decisions explicit.

### 1.2 Non-Goals for v1

- No automatic netting between TO BE RECEIVED and TO BE PAID.
- No currency conversion, exchange rates, or cross-currency allocation.
- No multi-user login or cloud synchronization. The design leaves room for both, but does not implement them.
- No hard deletion of financial history by default.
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
- Effective dates may precede `recorded_at`. By default, future-dated entries are rejected; a settings flag may allow them later.
- Accounting semantics are **date-level buckets**: a repayment may allocate to any obligation whose `effective_date <= repayment.effective_date`, including the same day. End-of-day cumulative balance must never be negative.
- Display/report ordering is deterministic: `(effective_date, recorded_at, id)`.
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
10. Every ledger mutation writes at least one audit event in the same database transaction.
11. Updates increment `version`; a stale version is rejected. Deleted rows cannot be edited.
12. All monetary arithmetic uses checked 64-bit integer operations; overflow is an error, never a wrap or a float.
13. Transactions, allocations, audit, and idempotency records are written atomically.
14. Default reports include only active transactions, in deterministic order, with separate currencies and separate account sides.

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
- Primary keys are application-generated `TEXT` identifiers (UUID v4, or ULID/UUIDv7 if the team accepts time-ordered IDs). Client-generated IDs make backup/restore and future offline sync deterministic and avoid autoincrement collisions.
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
| `scale` | INTEGER | NOT NULL, 0..4 (e.g. JPY=0, INR/USD=2, KWD=3) |
| `name` | TEXT | NOT NULL, display name; not used for calculations |

Seed required currencies at database creation and in migrations. Never reinterpret existing money when a currency's scale changes; that requires an explicit data migration.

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
- A person with any transaction/account history cannot be hard-deleted. Soft delete/archive is the normal removal path. Hard delete is allowed only for a person with zero accounts/transactions/report references and is audited.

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
- Balance is derived; there is no editable balance column.
- `person_id`, `kind`, and `currency_code` are immutable after creation. Changing them is a delete/recreate operation, which is rejected if the account has transactions.
- A closed account rejects new transactions. Reopening is an explicit audited update, if supported.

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

- Audit rows are inserted in the same transaction as the ledger change. A failed operation leaves no audit row.
- Audit is never updated or deleted by normal DAOs. Only an explicit retention/purge migration or maintenance job may remove old audit data, and that must be a documented product decision.
- Before/after snapshots include transaction fields and, for transaction operations, the complete allocation set so an edit can be reconstructed.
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

### 3.9 `report_exports`

Optional metadata/snapshot for generated PDF reports. This is not the ledger; it makes exports discoverable and optionally reproducible.

| Column | Type | Constraints / notes |
| --- | --- | --- |
| `id` | TEXT | PK |
| `report_type` | TEXT | NOT NULL, CHECK IN (`PERSON_STATEMENT`, `ACCOUNT_STATEMENT`, `ALL_PEOPLE_SUMMARY`, `AUDIT_LOG`) |
| `generated_at` | INTEGER | NOT NULL, UTC epoch millis |
| `as_of_date` | INTEGER | Nullable, epoch day |
| `from_date` | INTEGER | Nullable, epoch day |
| `person_id` | TEXT | Nullable, FK → `people(id)` ON DELETE SET NULL |
| `account_id` | TEXT | Nullable, FK → `accounts(id)` ON DELETE SET NULL |
| `currency_code` | TEXT | Nullable, FK → `currencies(code)` ON DELETE RESTRICT |
| `parameters_json` | TEXT | NOT NULL |
| `model_json` | TEXT | Nullable; immutable report data snapshot if exact reproduction is required |
| `file_uri` | TEXT | Nullable; app-private or SAF URI for the PDF |
| `file_sha256` | TEXT | Nullable; hash of the generated PDF bytes |
| `model_schema_version` | INTEGER | NOT NULL DEFAULT 1 |

Indices: `(report_type, generated_at)`, `(person_id, generated_at)`, `(account_id, generated_at)`.

Whether `model_json` is always populated, only on request, or never populated is an open decision (see §11). Storing the PDF binary in SQLite is not recommended; store the file outside the database and keep a URI/hash here.

---

## 4. Money Representation and Checked Arithmetic

### 4.1 Storage Rules

- All money is stored as `INTEGER` minor units mapped to Kotlin `Long` (SQLite signed 64-bit integer). Never store money as `REAL`, `Float`, `Double`, formatted text, or decimal string in the database.
- A transaction inherits its currency and scale from its account; no transaction can be stored with a different scale. The scale is read from `currencies.scale`.
- Amounts on transactions and allocations are strictly positive; direction is encoded by transaction type. `Long.MIN_VALUE` is never a valid money value.
- SQLite's signed 64-bit range is approximately ±9.22 × 10^18 minor units. The practical maximum transaction size is a product limit to be set (see §11) to preserve headroom for aggregate calculations.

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

If any sum would overflow 64-bit minor units, reject the operation with `AmountOverflow` and leave the database unchanged. Do not clamp, wrap, or switch to floating point. Tests must exercise `Long.MAX_VALUE` boundaries, multiple large transactions whose sum overflows, and negative/abs edge cases.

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
| `CreatePerson` / `UpdatePerson` / `ArchivePerson` / `DeleteEmptyPerson` | Person lifecycle | Person row + audit |
| `RecordTransaction` | Create `LEND`, `RECEIVE_REPAYMENT`, `BORROW`, or `PAY_REPAYMENT`, optionally supplying allocations | Account ensure + transaction + allocations + validation + audit |
| `EditTransaction` | Change amount, effective date, note, and/or allocation plan | Version check + update + allocation replacement + full revalidation + audit |
| `DeleteTransaction` | Soft-delete repayment (and allocations) or obligation (with optional reallocation plan) | Version check + soft delete + allocation changes + revalidation + audit |
| `CloseAccount` / `ReopenAccount` | Operational account state | Account update + audit |
| `RestoreBackup` | Replace all wallet data from validated backup | Delete in reverse dependency order + insert parents-first + validate + audit |

### 5.3 Create Transaction Flow

Inside one `withTransaction`:

1. Validate command shape: non-blank person, valid type, positive amount, currency/scale, valid date (future date rejected unless `allow_future_dated`), note normalization, idempotency key/hash if present.
2. Resolve person (must not be deleted; archived/closed-account rules apply) and ensure the account for `(person, kind implied by type, currency)` exists. Create it atomically if missing.
3. Insert the transaction row. For a repayment, allocations must be supplied or generated by the deterministic auto-allocator; for an obligation, no allocations are allowed.
4. Validate the allocation plan and run `validateAccount(accountId)` over the active graph.
5. Insert/replace allocation rows for a repayment.
6. Insert audit event with before/after snapshot and correlation ID.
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

1. Load all active transactions for the account ordered by `(effective_date, recorded_at, id)`.
2. Load all allocations whose repayment and obligation belong to the account (active transactions only). Reject any allocation referencing a missing or deleted transaction.
3. Verify every transaction type matches the account kind. Verify every allocation type pair (`RECEIVE_REPAYMENT→LEND`, `PAY_REPAYMENT→BORROW`), same account, and `obligation.effective_date <= repayment.effective_date`.
4. Fold obligations and allocations with checked arithmetic:
   - `allocated[obligation] = Σ allocation.amount`, never exceeding `obligation.amount`;
   - `allocated[repayment] = Σ allocation.amount`, exactly equal to `repayment.amount`, and at least one allocation;
   - remaining per obligation `= amount - allocated >= 0`.
5. Track per-account and per-date cumulative balance using checked arithmetic; ensure balance never becomes negative at the end of any effective date. The allocation rules above mathematically imply non-negative cumulative balance, but the replay asserts it explicitly as defense in depth.
6. Return a structured validation error on the first violation, or success. Never partially compensate with negative amounts.

For performance, the common case may first run indexed constraint queries (sum allocations per obligation, sum allocations per repayment, offending date join), followed by replay. For personal-finance scale, replaying one account is small and simpler to prove correct. Benchmark the chosen strategy (§9) and revisit if accounts grow very large.

### 5.5 Editing Semantics

Editable fields and rules:

| Entity | Editable fields | Rules |
| --- | --- | --- |
| Person | `name`, `phone`, `note`, `is_archived` | Normalize name; archive preserves history; no balance impact |
| Account | `closed_at` (close/reopen) | Structural fields immutable; close blocks new transactions |
| Obligation (`LEND`/`BORROW`) | `amount_minor`, `effective_date`, `note` | New amount ≥ sum of allocations; new date ≤ effective date of every allocation's repayment; otherwise supply a valid allocation plan. Existing allocations are retained when valid. |
| Repayment (`RECEIVE_REPAYMENT`/`PAY_REPAYMENT`) | `amount_minor`, `effective_date`, `note`, allocation plan | New allocation sum must equal new amount; all allocations must satisfy date/capacity rules; if existing plan becomes invalid, explicit reallocation plan is required. |
| Any transaction | `type`, `account_id` (person/kind/currency) | Immutable in v1. To change type or account, delete and recreate with audit; this avoids ambiguous conversion between obligation and repayment. |

Edit flow:

1. Start `withTransaction`; load active transaction and verify `expectedVersion == row.version` (optimistic concurrency).
2. Validate immutable fields are unchanged; compute new values.
3. For a repayment, replace the allocation set atomically if an allocation plan is provided or existing allocations are invalid; for an obligation, delete/reject any attempt to add allocations.
4. Run `validateAccount(accountId)` for both old and new account if account could change (it cannot in v1, so one account suffices).
5. Update row with `WHERE id = :id AND version = :expectedVersion AND deleted_at IS NULL`, increment version; if affected rows != 1, rollback and return `VersionConflict` or `NotFound`.
6. Write audit with complete before/after state (including allocations) and commit.

### 5.6 Deletion Semantics

Deletion is soft delete by default (`deleted_at`, `deleted_reason`, `updated_at`, version increment) plus an audit event. No financial row is physically removed by normal operations.

- **Delete repayment**: in one transaction, mark the repayment deleted, delete its allocation rows, validate the account (removing a repayment only increases capacity, so it should pass unless data was already corrupt), and write audit. Obligations' remaining amounts increase accordingly.
- **Delete obligation with no allocations**: mark deleted, validate account, audit. Capacity decreases by the unused obligation amount; the balance remains non-negative if all repayments are allocated to other obligations.
- **Delete obligation with allocations**: default behavior is to reject with `ObligationHasAllocations` unless the command supplies a replacement allocation plan that moves the freed allocations to other eligible active obligations (same account, obligation date ≤ repayment date, capacity available). Apply deletion and replacement allocations atomically, then validate. Never cascade-delete repayments silently.
- **Delete person**: requires no accounts/transactions; otherwise reject and require archive/soft delete. Person soft delete hides the person but retains history for reports/audit.
- **Restore deleted transaction**: not part of v1. If added later, validate all invariants and version on restore; treat it as a new audited mutation.

### 5.7 Backdated Mutation Checks

- On create/update, check `effective_date <= today` unless `allow_future_dated = 1`. Use the injected date provider; never rely on device wall-clock inside low-level SQL.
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
├── ValidationError(InvalidAmount | InvalidDate | FutureDateNotAllowed | InvalidInput)
├── AmountOverflow
├── CurrencyMismatch / CurrencyScaleMismatch
├── NotFound (Person | Account | Transaction)
├── AlreadyDeleted / ArchivedPerson / ClosedAccount
├── Overpayment(accountId, effectiveDate, requested, available)
├── AllocationError(SumMismatch | TypeMismatch | AccountMismatch | DateInvalid | ExceedsObligation | MissingAllocation)
├── ObligationHasAllocations
├── VersionConflict
├── IdempotencyConflict
└── BackupError(Format | Checksum | SchemaVersion | ReferentialIntegrity | InvariantViolation)
```

All errors are non-destructive: the caller receives a reason and the database remains unchanged.

---

## 6. Read Model and PDF Report Data

### 6.1 Query Principles

- Default reads filter `deleted_at IS NULL`. History/audit queries explicitly opt in.
- Balances and remaining amounts are computed from active transactions and allocations; no cached balance is authoritative.
- All report data is built inside one short read transaction/snapshot so the header, lines, allocations, and totals are mutually consistent even if a write occurs during PDF rendering.
- Use checked arithmetic when folding report lines and computing opening/closing balances. SQL may pre-filter/order rows, but Kotlin performs the final folds so overflow maps to `AmountOverflow`.
- Reports never sum across currencies or across the two account sides. Show each currency/side separately.
- Ordering is always deterministic: `(effective_date, recorded_at, id)` for statement lines; `(normalized_name, id)` for people lists.

### 6.2 Report Data Structures

Conceptual immutable model (not source code):

```text
ReportEnvelope
  reportId, reportType, generatedAt, asOfDate, fromDate?
  walletId, appVersion, roomSchemaVersion, locale, timezone
  filters, modelSchemaVersion, sourceSnapshotHash?

PersonSummary
  personId, displayName, isArchived
  receivable: List<CurrencyBalance>   // TO_BE_RECEIVED
  payable:    List<CurrencyBalance>   // TO_BE_PAID
  // never add receivable and payable across currencies; no implicit netting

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

AllPeopleSummary
  asOfDate, rows: List<PersonSummary>
```

All monetary fields are `Long` minor units plus currency code/scale. PDF code must never receive pre-formatted ambiguous strings or floating-point values for calculation.

### 6.3 Report Queries

| Report | Data needed | Default filters/order |
| --- | --- | --- |
| Person statement | Person, both accounts, all active transactions for person/account(s), allocations for repayments, obligations summary | `effective_date <= asOfDate` (and optional `fromDate..asOfDate`), ordered by `(effective_date, recorded_at, id)`; separate receivable/payable sections |
| Account statement | One account's active transactions, allocations, running balance | Same ordering; opening = balance of active transactions before `fromDate`; closing = as-of balance |
| All-people summary | Active/archived people with nonzero balances (or optionally all people), grouped by currency and side | Deterministic name order; multi-currency sections |
| Audit/voided report | `audit_log` plus optionally soft-deleted/voided transactions | Explicit `includeDeleted = true`; clearly marked; not the default financial statement |

As-of rules:

- `asOfDate` is inclusive. `openingBalance` for a `fromDate` is the checked sum of active transactions with `effective_date < fromDate`.
- Running balance starts at opening, applies each line's signed effect, and must equal the direct as-of balance at the end.
- Deleted transactions are excluded even if they existed on the as-of date, because deletion is a current-state soft delete. If bit-for-bit historical reproduction of a previously issued PDF is required, use `report_exports.model_json` or the saved PDF/hash; see §11.
- A person's archived/deleted state is shown, but financial history remains available for statements. If a person was renamed, current name is used unless the export snapshot stores the historical name.

### 6.4 PDF Rendering Rules

- Build `ReportEnvelope` + report model inside the read transaction; release the transaction; render the PDF from the immutable model.
- Convert minor units to display strings in one centralized formatter using integer/BigDecimal methods and the account/currency scale. Never use `Double`, `Float`, or uncontrolled `NumberFormat` on a `Long` that could be misinterpreted as a major unit.
- Format dates from epoch-day using the report timezone/locale, not the system default mutably. Use UTC or the configured locale consistently; document the chosen timezone (see §11).
- Include report title, person/account identification, `asOfDate`, optional `fromDate`, currency code/scale, generated timestamp, page numbers, and a legend for the four types.
- Include allocation details for repayments (which obligations were repaid and remaining amounts) when the selected report template requests reconciliation detail.
- Escape/encode Unicode names and notes with a font that supports them; wrap long notes safely. Handle very long statements with pagination/streaming.
- Persist `report_exports` metadata and file hash/URI after successful file creation in a short transaction; if persisted snapshot mode is enabled, store `model_json` atomically. PDF rendering itself stays outside the database transaction.
- Zero-balance people: include only if the report requests "all people"; default summary may omit zero-balance people to reduce PDF size (product decision, §11).

---

## 7. Backup and Restore

There are two complementary backup mechanisms. The **logical JSON backup** is the primary user-facing export/restore format because it is portable, inspectable, versioned, and can validate domain invariants before touching live data. The **SQLite file snapshot** is a full-fidelity device/debug backup for exact schema/data replication and is restored by file replacement.

### 7.1 Logical Backup Format

Use a UTF-8 JSON document (optionally compressed/encrypted at the container level). Header fields:

```json
{
  "format": "haala-wallet-backup",
  "formatVersion": 1,
  "roomSchemaVersion": 1,
  "appVersion": "x.y.z",
  "exportedAt": "2026-12-26T10:15:30Z",
  "walletId": "…",
  "defaultCurrencyCode": "INR",
  "counts": {
    "people": 0,
    "accounts": 0,
    "transactions": 0,
    "repaymentAllocations": 0,
    "auditLog": 0,
    "reportExports": 0,
    "currencies": 0,
    "walletSettings": 1
  },
  "payload": {
    "currencies": [],
    "people": [],
    "accounts": [],
    "transactions": [],
    "repaymentAllocations": [],
    "auditLog": [],
    "reportExports": [],
    "walletSettings": {}
  },
  "payloadSha256": "hex-sha256-over-canonical-payload"
}
```

Format rules:

- Amounts are encoded as **decimal strings** in JSON (for example `"amountMinor": "123456"`) or another explicitly documented exact-integer representation, to avoid JavaScript/other parser precision limits. Parsing must use strict integer parsing and checked range validation.
- Dates use ISO `YYYY-MM-DD` or epoch day with an explicit documented convention; timestamps use ISO-8601 UTC or epoch milliseconds consistently. Pick one representation per field and version it in `formatVersion`.
- IDs are preserved exactly as stored. Include soft-deleted rows/tombstones and all audit rows by default so restore is complete; for a "compact" export option, document exactly what is omitted and whether it is restorable.
- `payloadSha256` covers a canonical serialization of `payload` (stable key order, UTF-8, no insignificant whitespace). The checksum detects accidental corruption; encryption/authentication is required for tamper resistance and confidentiality.
- Include `walletSettings` and `currencies` needed by accounts. Report PDFs themselves are not embedded; metadata/URIs/hashes and optional model snapshots are included, and missing external PDF files are reported after restore.
- `counts` are verified against parsed payload; a mismatch is a checksum/format error.

### 7.2 Export Procedure

1. Open one read transaction/snapshot (Room transaction or consistent SQLite snapshot) so all tables are read at the same point in time even if writes occur concurrently.
2. Stream/query all tables in deterministic order (currencies, people, accounts, transactions, allocations, audit, report exports, settings).
3. Serialize with exact integer/date conversion; compute the payload hash over canonical payload.
4. Write to a temporary file in app-private storage, fsync/close, then atomically rename or copy to the user-selected destination (SAF/app-private). Do not mark backup successful until the write completes.
5. Optionally update `wallet_settings.last_backup_at` and write a `BACKUP_EXPORT` audit event in a separate short transaction. Export itself never mutates ledger data.

For large wallets, use a streaming JSON writer rather than building one huge string/object in memory. If data size can be very large, stage to a temporary file/on-disk SQLite database and validate before finalizing.

### 7.3 Restore Procedure and Validation

Restore is **all-or-nothing**. Validation happens before any live-table mutation, and all live writes happen in one Room transaction.

Phase 1 — parse and validate (no live writes):

1. Check file magic/format name and `formatVersion`. Reject unsupported newer format versions; migrate supported older backup formats through an explicit backup upgrader (separate from Room schema migration).
2. Check size limits and JSON structure; reject duplicate keys/IDs where required; verify `counts`; compute and compare `payloadSha256` using constant-time comparison if relevant to integrity.
3. Parse currency codes/scales; parse all money strings strictly as positive minor units; parse dates/timestamps; validate enum codes.
4. Validate referential integrity in memory: accounts → people/currencies; transactions → accounts; allocations → transactions; report exports → optional people/accounts/currencies; settings → currency.
5. Validate uniqueness: person/account keys, transaction IDs, account `(person, kind, currency)`, allocation composite keys, idempotency keys/hashes.
6. Rebuild the active ledger graph and run `LedgerInvariants` validation on every account using checked arithmetic, including:
   - each repayment is fully allocated and each allocation is valid;
   - no allocation references a soft-deleted transaction;
   - obligation remaining non-negative;
   - cumulative per-date balances non-negative;
   - no cross-account/type/currency allocations;
   - all money values positive and within range.
7. Validate wallet settings/default currency and report export references. Reject a backup whose `roomSchemaVersion` is newer than the app's supported schema. Older schema versions may be transformed by the backup upgrader into the current backup model before validation.

Phase 2 — apply (single transaction):

1. Open `database.withTransaction { … }`.
2. For `REPLACE_ALL` (default restore):
   - Delete live rows in reverse dependency order: `report_exports` → `repayment_allocations` → `transactions` → `accounts` → `people` → `wallet_settings` → unused currencies (or all currencies then reinsert seed/backup currencies). Respect FKs; no destructive cascade assumptions.
   - Insert in forward order: currencies → people → accounts → transactions → repayment_allocations → report_exports → wallet_settings. Use `ABORT` on conflict; never `REPLACE`/`IGNORE` during restore.
   - Use batched inserts for performance but keep the entire operation in one transaction.
3. For `MERGE_REJECT_CONFLICTS` (optional mode):
   - Insert rows missing from live DB; if an ID exists, require canonical content equality or return a conflict; reject any unique-key collision (account natural key, idempotency key) rather than silently remapping or overwriting.
   - Revalidate affected accounts and full invariants after merging.
4. Run post-insert invariant SQL checks (`PRAGMA foreign_key_check`, orphan checks, sum checks) and domain validation inside the transaction.
5. Insert a `RESTORE` audit event with backup metadata (file hash, format/schema version, counts, source) inside the same transaction; update `wallet_settings.last_restore_at` and `wallet_id` as appropriate. Decide whether to preserve backup audit plus this event (recommended).
6. Commit. If any step fails, rollback; the existing live database remains unchanged and usable.

Additional restore rules:

- Restore must not import `room_master_table` or Room identity hash from the backup; the database schema is managed by Room migrations, not by the backup payload.
- Preserve soft-deleted tombstones from the backup; a restored "deleted" transaction must not have active allocations (validated in Phase 1).
- Idempotency keys from the backup may collide with existing ids only in merge mode; replace mode replaces them cleanly.
- Restore with newer app/schema/format: refuse with a clear error; do not downgrade or silently drop fields.
- On very large backups, avoid holding large parsed object graphs and then writing twice if memory is constrained; consider a disposable staging SQLite file for Phase 1 validation, then import from staging in one transaction. For expected personal-finance sizes, in-memory validation is simpler and deterministic.

### 7.4 SQLite File Backup and Restore

For exact device migration/debugging:

- **Export**: create a consistent SQLite snapshot using `VACUUM INTO` where supported by the device SQLite version, or close all Room connections after a WAL checkpoint and copy the `.db` file (and ensure `-wal`/`-shm` are handled). Never copy only the main DB file while WAL has uncheckpointed writes. Record schema/user version, app version, and hash in a sidecar manifest.
- **Restore**: verify the file is a valid SQLite database for this app (`PRAGMA integrity_check`, expected application identity/tables, supported schema version). Close the Room database, keep a safety copy of the current DB, atomically replace the database file (remove stale `-wal`/`-shm`), reopen Room so migrations run if the file is older, then validate invariants. Reject files from newer schema versions.
- File restore replaces the entire database; it cannot merge. It is best kept as an internal/debug/device-transfer feature or clearly labeled "full replacement".
- Android Auto Backup/cloud backup is not a substitute for a verified app-level restore flow. Exclude WAL/SHM and sensitive DB from unencrypted cloud backup unless the backup is encrypted and the restore path is tested.

### 7.5 Security and Privacy of Backups

Financial data, phone numbers, notes, and audit JSON are sensitive. Store backups in app-private storage or SAF with explicit user consent; encrypt archives using Android Keystore-backed authenticated encryption (AES-GCM) or a user-passphrase-derived key. A SHA-256 checksum is integrity against corruption, not a substitute for authentication/encryption. Expire temporary export files and avoid logging payloads. Document backup retention and deletion behavior.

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
- Seed currencies/settings in migration for existing installs; make seeds conflict-safe (`INSERT OR IGNORE` only for immutable catalog rows, never for financial data).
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

- Parse/format round-trip for scales 0, 2, 3; reject negative, zero (for transaction amounts), blank, non-numeric, extra decimals, oversized values.
- `Long.MAX_VALUE` parsing/sum overflow returns `AmountOverflow`, never wraps; distinguish `Long.MIN_VALUE` from valid positive money.
- `addExact`/`subtractExact`/`multiplyExact` wrappers throw/map correctly; balance fold rejects overflow.
- Formatting uses exact integer/BigDecimal output, including locale grouping; test Unicode/currency symbols and no Double path.
- Property-based test: random amounts and scales round-trip through parse/format/backup string without loss.

### 9.2 Ledger Rules (pure JVM domain tests)

- Four-type matrix: LEND/RECEIVE_REPAYMENT affect only TO_BE_RECEIVED; BORROW/PAY_REPAYMENT affect only TO_BE_PAID; wrong type/account rejected.
- Independent sides: same person owes and is owed simultaneously; balances remain gross; no automatic netting.
- Partial repayment: one repayment against part of one obligation; multiple repayments against one obligation; repayment split across multiple obligations; FIFO deterministic order.
- Overpayment prevention: repayment exceeds obligation remaining; repayment exceeds total eligible capacity; cross-account/person/currency allocation rejected; unallocated repayment rejected; zero allocation rejected.
- Backdating: earlier obligation allowed; earlier repayment rejected when no eligible capacity; same-day obligation/repayment allowed; moving obligation after allocated repayment rejected; moving repayment before allocated obligation rejected; adding backdated entries respects historical capacity.
- Edit rules: amount/date/note updates; lowering obligation below allocated sum rejected; repayment amount change requires matching allocation plan; allocation replacement atomic; immutable type/account changes rejected.
- Delete rules: delete repayment removes allocations and restores capacity; delete unused obligation succeeds; delete allocated obligation blocked without valid reallocation; delete obligation with valid reallocation succeeds; deleted rows excluded from balances; audit snapshot contains before/after.
- Archive/closed-account rules; person hard-delete blocked when history exists.

### 9.3 Room DAO / Repository Instrumented Tests

- Entity constraints: FK rejects orphan account/transaction/allocation; unique account natural key; unique idempotency key; composite allocation PK prevents duplicate pair; positive-amount check/validation; version/required fields.
- Repository create for all four types writes transaction + allocations + audit atomically; forced failure after transaction insert leaves no transaction, allocation, or audit row.
- Idempotent retry returns same transaction; same key with different payload returns `IdempotencyConflict`.
- Optimistic concurrency: stale `expectedVersion` edit/delete returns `VersionConflict` and does not modify data.
- Concurrent coroutine test (real file/in-memory DB): two simultaneous full repayments against one obligation; at most one succeeds and final remaining is non-negative; concurrent edits serialized.
- Soft-delete queries exclude deleted rows; audit/history queries find them; `Flow` emits updated balances after commit and not mid-transaction.
- `validateAccount` catches manually corrupted rows (if injected in test) such as allocation to wrong type/account/date, over-allocation, missing repayment allocation, allocation to deleted transaction.

### 9.4 Report/PDF Data Tests

- Golden fixture with multiple people, both account sides, partial/split repayments, backdated rows, soft-deleted row, archived person, and two currencies.
- As-of boundary tests: `fromDate`/`asOfDate` inclusive/exclusive boundaries; opening balance before `fromDate`; running balance equals direct computed balance at every line; closing equals direct as-of balance.
- Deterministic ordering for same-day rows (`recorded_at`, `id` tie-break).
- Deleted transactions excluded by default; audit/voided report includes them with status; person/account/currency filters.
- Multi-currency never summed together; receivable/payable never netted in summary; zero/negative/overflow checks.
- Snapshot consistency: blocking writer or concurrent update during report model build cannot produce mismatched totals.
- PDF formatter/golden test: minor-unit formatting for scale 0/2/3, locale grouping, long names/notes, Unicode font/escaping, pagination; exact round-trip of stored model snapshot (if enabled).

### 9.5 Backup/Restore Tests

- Full round-trip export → restore (REPLACE_ALL) of fixture containing all tables, soft-deleted rows, audit, extreme `Long` values, Unicode, idempotency metadata, settings, report snapshot; restored canonical model equals original and invariants pass.
- Checksum tampering, invalid JSON, unsupported newer format/schema, wrong counts, duplicate IDs, orphan FKs, wrong currency scale, over-allocated obligation, unallocated repayment, allocation to deleted transaction, cross-account allocation: each rejected before live writes; original DB unchanged.
- Failure injection mid-restore (e.g., constraint failure/insert exception) rolls back completely; original data intact; no partial reset.
- Merge mode: missing rows inserted; identical existing rows accepted; colliding IDs/natural keys/idempotency keys rejected; resulting account invariants validated.
- Old backup format/schema upgrader tests; restore of backup with missing external PDF reports reports missing files without failing ledger restore.
- SQLite file snapshot tests: WAL checkpoint/consistency, file restore with migration, newer-schema rejection, stale `-wal` cleanup (if implemented).
- Export during concurrent writes yields a consistent snapshot (no torn ledger).

### 9.6 Property-Based / Fuzz Tests

- Generate random sequences of valid creates, edits, backdated entries, partial/split repayments, deletes, and reallocations. After each operation assert all `LedgerInvariants`, checked arithmetic success/typed error, and deterministic report totals.
- Generate invalid allocation/amount/date combinations and assert they are rejected without mutation.
- Randomly export and restore valid models and assert canonical equality and invariant preservation.

### 9.7 Migration Tests

- Upgrade from every historical schema version to current with populated data; assert counts, amounts (including boundary values), timestamps/dates, allocations, audit, settings preserved.
- Verify all constraints, indices, and triggers/views after migration; `PRAGMA foreign_key_check`, `PRAGMA integrity_check`; Room schema validation passes against exported current schema.
- Verify downgrade/newer-schema is refused cleanly; fresh install matches expected schema; backup→upgrade→restore path works.

### 9.8 Test Fixtures and CI Gates

- Deterministic fixtures/builders for money, dates, IDs, people, accounts, obligations, repayments, allocations, and backups.
- CI must run JVM unit/property tests, instrumentation tests (Room/DAO/repository/report/migration), and static checks that production config does not enable destructive migrations.
- Include a performance smoke test/benchmark for a large account (e.g., thousands of transactions) to measure `validateAccount` and export/restore; set a threshold/alert rather than assuming scale.

---

## 10. Risks and Mitigations

| # | Risk | Impact | Mitigation |
| --- | --- | --- | --- |
| R1 | Cross-table ledger invariants (allocation sums, type/account match, date ordering, active references) cannot all be expressed as simple Room annotations. Direct SQL, restore bugs, or future code could bypass validation. | Corrupt balances/overpayment. | Single write facade; validate inside every write transaction; validate Phase 1 on restore; DB constraints for what Room supports; optional triggers recreated in migrations; invariant tests/property tests; never expose raw write DAOs to UI. |
| R2 | SQL aggregates or Kotlin sums can overflow 64-bit minor units; SQLite type coercion can differ if real values ever enter. | Wrong balances or crashes; silent corruption. | Integer-only columns/expressions; checked Kotlin arithmetic for critical folds; SQL `SUM` only over integers and not `TOTAL()`; overflow error tests; set a documented practical maximum; never store/derive money from doubles. |
| R3 | `validateAccount` replay cost grows with account history; running it on every write can cause UI jank/long write locks on large ledgers. | Slow edits/reports; blocked writers; ANR. | Indexed pre-checks plus replay for affected account; background dispatcher; benchmark at realistic scale; revisit with derived snapshots/materialized balance cache only if rebuilt in same transaction and verifiable. Long transactions avoided. |
| R4 | Backdated edits/deletions can invalidate historical allocations or alter already-issued reports. | Rejected edits confuse users; previously issued PDFs differ from current data. | Explicit allocation plan errors with available capacity; atomic revalidation; snapshot report exports (`model_json`) or archived PDFs for reproducibility; clear "as of/current" semantics. |
| R5 | Soft delete vs privacy/hard-delete expectations and audit PII retention. | Regulatory/privacy concerns; audit bloat. | Default soft delete with documented retention; explicit purge/export policy; encrypted backups; avoid logging PII; decide retention period; purge only via audited maintenance with backup considerations. |
| R6 | Concurrency and offline retries: double taps, concurrent repays, stale edits, clock skew, Room nested transaction misuse. | Duplicate transactions, lost edits, overpayment. | Single-writer Room transactions; idempotency key + hash; optimistic version predicates; `withTransaction` at service boundary; injected clock; concurrent tests; no validation outside transaction. |
| R7 | Migration failure or destructive fallback bricks the app; schema export/triggers/constraints drift. | Data loss/inability to open DB. | Export schemas in VCS; forward-only explicit migrations; no production destructive fallback; migration tests from every version; validate constraints/triggers; pre-migration backup guidance; rollback on failure. |
| R8 | Backup format/schema mismatch, partial restore, tampered/invalid data, missing PDF files, huge backup memory/ANR. | Data loss or invalid ledger after restore. | Versioned backup format; checksum; full Phase 1 invariant validation; single atomic transaction; reject conflicts/newer versions; streaming export; transactional replace; test failure injection/tamper; encrypt backups. |
| R9 | File backup copied while WAL is uncheckpointed or DB open; restore leaves stale WAL/SHM. | Corrupt/incomplete snapshot. | Use `VACUUM INTO` or checkpoint+close before copy; verify SQLite header/`integrity_check`; atomic replace and remove WAL/SHM; test file restore/migration. Prefer logical backup for user flow. |
| R10 | Multi-currency display/aggregation mistakes (summing currencies, wrong scale, locale rounding). | Misleading PDFs/balances. | Per-currency accounts; scale from catalog; no FX; report models separate by currency; exact integer/BigDecimal formatting; golden tests. |
| R11 | Date/timezone bugs: storing dates as UTC instants shifts calendar dates; device timezone changes alter reports. | Transactions on wrong day; wrong backdating. | Store `effective_date` as epoch day chosen by user; store timestamps separately UTC; format dates in configured report timezone; injected date provider; date boundary tests. |
| R12 | ID/order assumptions in backups/sync (UUIDv7/ULID clock skew, merge collisions). | Nondeterministic ordering or conflicts. | Use collision-resistant app IDs; ordering tie-breaks on recorded_at+id; date-level accounting; merge rejects conflicts explicitly; future sync needs tombstones/version vectors (not in v1). |
| R13 | Report generation inside a long read transaction or formatting from `Long` naively (`Long` as rupees → `Double`). | Lock contention, wrong PDF amounts. | Build immutable report model in short snapshot transaction; render outside; central exact formatter; snapshot tests. |
| R14 | Android Auto Backup/cloud backup or logs leak financial data. | Privacy/security breach. | App-managed encrypted backups; exclude sensitive DB/WAL from unencrypted auto backup or encrypt; redact logs; SAF/app-private temp cleanup. |
| R15 | Trigger/check hardening added in callbacks can disappear on table rebuild/migration, giving false sense of enforcement. | Constraint gaps after upgrade. | Treat repository validation as authoritative; if triggers are used, recreate in every migration and test behavior; migration schema tests. |

---

## 11. Unresolved Decisions (Require Product/Owner Input)

Recommended defaults are listed so implementation can proceed if no decision is made, but each item should be confirmed.

| # | Decision | Recommended default | Why it matters |
| --- | --- | --- | --- |
| D1 | Should overpayment/advance credit ever be allowed (person pays more than owed, creating a credit/negative receivable)? | **No** — reject overpayment; no unallocated repayments. If later desired, model an explicit credit/advance feature and migration, not negative amounts. | Defines ledger invariants, UI, and allocation schema; current design enforces strict prevention. |
| D2 | Naming/labels of the four types and whether "received/paid" are strictly repayments. | Canonical codes in §2.2; localize UI labels. Reject generic income/expense interpretation. | Prevents domain ambiguity and enum churn. |
| D3 | Should TO BE RECEIVED and TO BE PAID be netted for display or settlement? | Keep separate gross accounts; optional UI-only "net position" clearly labeled; no DB netting. | Netting changes balances/report semantics and requires settlement transactions. |
| D4 | Multi-currency support: single wallet currency vs per-person multi-currency; FX conversion? | Per-account currency without FX; default one currency; never sum across currencies. Add FX only with explicit rate model. | Affects accounts uniqueness, reporting, and money precision. |
| D5 | Default currency, supported currency scales, max transaction/aggregate limits, rounding/format rules. | Configure at wallet setup; reject rounding; documented per-currency max with overflow guard. | Needed for input validation/PDF formatting and overflow headroom. |
| D6 | Backdating policy: allow future dates? minimum date (before person/account creation)? same-day ordering? | Reject future dates by default (`allow_future_dated=0`); allow any past date; date-level buckets and same-day eligibility as specified. | Affects validation UX and chronology. Add `effective_time` only if intra-day ordering is truly required. |
| D7 | Are `type`, `person`, and account structural fields editable after creation? | Immutable; delete+recreate for changes. | Determines conversion/reallocation complexity and audit semantics. |
| D8 | Delete/mutation policy: soft delete only vs restore deleted rows; obligation deletion auto-reallocate vs block; person archive vs delete; audit retention/GDPR purge. | Soft delete + audit; block allocated-obligation delete without plan; archive people with history; define retention before purge. | Affects schema tombstone handling, reports, and privacy compliance. |
| D9 | Allocation UX: mandatory explicit splits vs automatic FIFO with optional override; which strategy is default; how edits propose reallocation. | Explicit stored allocations; FIFO proposal by default; user can edit split before save. | Affects repository command API and PDF detail. |
| D10 | Report reproducibility: store immutable `model_json` for every export? Which reports include deleted/voided rows? Include zero-balance people? Report timezone/locale? | Exclude deleted/voided from financial reports; include only nonzero people in summary; store `model_json` snapshot when exact reproduction is promised (or always for exported PDFs). | Affects storage growth, report_exports schema usage, and historical accuracy. |
| D11 | Backup transport/format: is JSON primary and file copy debug-only? Merge mode needed? Which tables (audit/report snapshots) included? Automatic cloud backup? Encryption/key recovery? | JSON primary with replace; merge optional reject-on-conflict; include active + tombstones + audit + report metadata/snapshots; encrypted app-managed export; no plaintext cloud auto backup. | Affects format, security, restore UX, and data-loss recovery. |
| D12 | Multi-device/sync plans: IDs (UUIDv4 vs UUIDv7/ULID), device identity, conflict resolution, tombstones retention. | UUIDv4/ULID app-generated; single-device v1; preserve tombstones; add sync design separately. | ID format and tombstone policy affect future merge/sync and backup collisions. |
| D13 | Performance/scale target and whether to materialize derived balances/report summaries. | Keep derived source of truth; targeted benchmarks; add transactionally maintained cache only if measurements justify. | Full-account replay/correctness strategy depends on expected data sizes. |
| D14 | Authentication/actor model for audit (`actor`, device/user profile) and whether audit is user-visible. | Single local profile/device actor; audit internal unless audit report requested. | Affects audit schema/security and screen design. |
| D15 | Person/account hard-delete maintenance, data export/erasure, and backup implications. | No hard delete by default; explicit maintenance purge with warnings/audit and backup rotation. | Privacy/regulatory and referential integrity decisions. |
| D16 | Whether triggers/views are adopted for DB hardening vs repository-only validation. | Repository validation authoritative; optional triggers only if team commits to migration/test maintenance. | Affects schema migration complexity and defense-in-depth. |
| D17 | Exact PDF templates/content (allocation detail, page headers, signatures, report numbering, currency/locale display). | Include clear as-of/from dates, type legend, allocation detail, generated timestamp, page numbers; no signature in v1. | Affects report data model/rendering and tests. |
| D18 | Whether to support reversal transactions/refunds distinct from edit/delete, and handling of future settlement/netting operations. | No hidden reversal type in v1; use audited edit/delete with soft-delete history. | Adding a fifth transaction type requires explicit domain/migration change. |

---

## 12. Implementation Checklist (Acceptance Criteria)

The architecture is satisfied when:

- [ ] Room database exports schema JSON and has entities/indices/FKs matching §3.
- [ ] Four transaction types map exactly to separate account sides and balance formulas.
- [ ] All money is `Long` minor units; no floating-point money paths; checked arithmetic wrappers cover all folds/parses.
- [ ] Every repayment has explicit allocations summing to its amount; obligation remaining is derived and never negative.
- [ ] Overpayment is rejected atomically at obligation, date, account, and currency boundaries.
- [ ] Backdated create/edit/delete revalidates affected account invariants inside the same transaction.
- [ ] Edit/delete are audited, soft-deleted rows excluded from active queries/reports, version conflicts rejected, and idempotency handling tested.
- [ ] No multi-row mutation can partially commit; validation and writes share one transaction.
- [ ] Report models are immutable, consistent snapshots built inside a read transaction; PDF rendering formats exact minor units outside transactions.
- [ ] Logical backup validates fully before an all-or-nothing restore; file backup/restore guidance is implemented safely; backups are encrypted/protected.
- [ ] Migrations are forward-only, exported, non-destructive, and tested from every version with data preservation and invariant checks.
- [ ] Essential tests in §9 exist and run in CI, including property/concurrency/migration/backup tests.
- [ ] Risks in §10 are accepted/mitigated and decisions in §11 are recorded with owners.

---

## 13. Owner-Confirmed Decisions for HAALA WALLET v1

This section records the owner-confirmed resolutions for v1. The original unresolved-decisions table in §11 is preserved unchanged as the historical record of the questions; all decisions D1–D18 are resolved here using the approved defaults and the confirmed v1 constraints below.

### 13.1 Confirmed v1 Constraints

- **Default wallet currency:** `LKR`. `wallet_settings.default_currency_code` is seeded/configured to `LKR` for v1. The `INR` value in the illustrative §7.1 JSON snippet is only an example.
- **Separate ledgers:** `TO_BE_RECEIVED` and `TO_BE_PAID` remain two separate gross ledgers. The same person may have both receivable and payable accounts; a person in one ledger is not excluded from the other.
- **Overall balance:** `Overall balance = closing TO_BE_RECEIVED − closing TO_BE_PAID`. This is a derived display/reporting value per currency (v1 default: `LKR`) and does not replace or net the underlying ledgers. Cross-currency aggregation remains prohibited by §6.1.
- **Transaction types:** Exactly four transaction types: `LEND`, `RECEIVE_REPAYMENT`, `BORROW`, `PAY_REPAYMENT`. No fifth type, reversal type, or settlement type is added in v1.
- **Operation mode:** Offline-first, single-device operation for v1. There is no multi-device sync, cloud sync, or multi-user login in v1.

### 13.2 Resolution of D1–D18

All decisions below are **Resolved** for HAALA WALLET v1.

| ID | Decision area | Owner-confirmed v1 resolution | Status |
| --- | --- | --- | --- |
| D1 | Overpayment / advance credit | Reject overpayment and unallocated repayments; no credit/advance balance is supported. Any future credit feature requires an explicit model and migration, never negative amounts. | Resolved |
| D2 | Type naming and semantics | Fix the canonical codes `LEND`, `RECEIVE_REPAYMENT`, `BORROW`, `PAY_REPAYMENT`; "received" and "paid" are strictly repayments, not generic income/expense. UI labels may be localized without changing stored codes. | Resolved |
| D3 | Netting / offsetting | Keep `TO_BE_RECEIVED` and `TO_BE_PAID` as separate gross ledgers with no database or settlement netting; allow the same person in both ledgers. Overall balance = closing `TO_BE_RECEIVED` minus closing `TO_BE_PAID` for display/reporting only (per currency; see §13.1). | Resolved |
| D4 | Multi-currency / FX | No FX conversion in v1. Keep per-account currency isolation and default to a single-currency `LKR` wallet; never sum across currencies. FX requires an explicit rate model in a future design. | Resolved |
| D5 | Default currency, scales, limits, rounding | Default wallet currency is `LKR` (ISO 4217; scale 2). Keep the supported scale catalog 0–4 per §3.2; reject silent rounding and extra fractional digits; document practical per-currency maximum transaction/aggregate limits with checked 64-bit overflow guards. | Resolved |
| D6 | Backdating policy | Reject future dates by default (`allow_future_dated = 0`); allow any past date. Use date-level buckets with same-day eligibility and deterministic `(effective_date, recorded_at, id)` ordering; do not add `effective_time` in v1. | Resolved |
| D7 | Editability of type, person, and account structure | `type`, `person_id`, and account structural fields (`person_id`, `kind`, `currency_code`) are immutable after creation. Changes require an audited delete-and-recreate; no in-place type conversion. | Resolved |
| D8 | Delete, mutation, and retention | Soft delete with audit is the default. Allocated-obligation deletion is blocked unless a valid reallocation plan is supplied; people with history are archived/soft-deleted; restoring deleted transactions is not in v1; define audit retention before any purge. | Resolved |
| D9 | Allocation UX | Allocations are always persisted explicitly. Default proposal is deterministic FIFO (oldest eligible obligation first by `(effective_date, recorded_at, id)`); the user may edit the split before saving; edits use the same allocation/reallocation contract and validation. | Resolved |
| D10 | Reports and reproducibility | Default financial reports exclude deleted/voided rows; the default all-people summary includes only people with nonzero balances; audit/voided reports are explicit opt-in. Store an immutable `report_exports.model_json` snapshot for exported PDFs/exact reproduction; format report dates in the configured report locale/timezone and store timestamps in UTC. | Resolved |
| D11 | Backup and restore | Logical JSON is the primary user-facing backup with `REPLACE_ALL` as the default restore mode; optional merge mode rejects conflicts. Include active rows, tombstones, audit, report metadata/snapshots, settings, and currencies; use app-managed encrypted export; no plaintext cloud auto backup. SQLite file snapshot remains internal/debug/device-transfer only. | Resolved |
| D12 | Multi-device, sync, and IDs | Offline-first, single-device operation for v1: no multi-device sync or conflict resolution yet. Use app-generated collision-resistant IDs (UUIDv4, or ULID/UUIDv7 only if time-ordered IDs are accepted); preserve tombstones; design sync separately later. | Resolved |
| D13 | Performance, scale, and derived balances | Transactions remain the source of truth with derived balances; benchmark realistic personal-finance scale for validation, export, and restore. Add a materialized balance/report cache only if measurements justify it and it is transactionally maintained and verified. | Resolved |
| D14 | Authentication and audit actor | Single local profile/device actor; no login or multi-user authentication in v1. The audit `actor` records this local device/profile identifier; audit remains internal unless an audit report is requested. | Resolved |
| D15 | Hard delete, data export, and erasure | No hard delete by default; hard delete only for empty people with no history. Any maintenance purge is explicit, warned, audited, and followed by backup rotation; logical backup supports user data export. | Resolved |
| D16 | Triggers and views hardening | Repository/domain validation is authoritative; use Room/SQLite constraints for additional hardening where supported. Triggers/views are not required in v1 and are optional only if the team commits to recreating and testing them in every migration. | Resolved |
| D17 | PDF templates and content | PDFs include clear as-of/from dates, person/account identification, currency/scale, four-type legend, repayment allocation detail, generated timestamp, and page numbers; no signature in v1. Each export is identified by its `report_exports.id`. | Resolved |
| D18 | Reversal, refund, and settlement types | No hidden reversal/refund type and no fifth transaction type in v1; corrections use audited edit or soft delete with retained history. Future reversal or settlement/netting operations require an explicit domain and schema migration. | Resolved |

---

*End of document.*
