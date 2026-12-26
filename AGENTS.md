# HAALA WALLET — Project Instructions

## Project identity
- App name: HAALA WALLET – Pay & Receive
- Package: com.haalawallet.app
- Platform: Android
- Language: Kotlin
- UI: Jetpack Compose + Material 3
- Database: Room / SQLite
- Default currency: LKR (Rs)
- Default language: Simple English

## Mandatory design reference
- Read docs/HAALA_DATABASE_DESIGN.md before implementing database or business logic.
- Follow Section 13: Owner-Confirmed Decisions for HAALA WALLET v1.
- Preserve the original design decisions and acceptance criteria.
- Never silently change approved requirements.

## Ledger rules
- TO BE RECEIVED: money given by the user and expected back.
- TO BE PAID: money received by the user and owed to someone.
- Keep both ledgers separate.
- The same person may exist in both ledgers.
- Overall balance = closing TO BE RECEIVED minus closing TO BE PAID.
- Implement exactly four transaction types.
- Reject overpayments and invalid repayments.
- Support partial repayments and backdated transactions.
- Store money as integer minor units.
- Use checked arithmetic and database transactions.

## Required features
- Manual person creation and Android contact picker.
- Preserve forms when opening or cancelling the contact picker.
- Never modify Android system contacts.
- Person history, editing and deletion with validation.
- Individual and ledger PDF reports.
- Correct opening balance, period transactions and closing balance.
- Versioned backup and validated restore.
- Optional WhatsApp sharing, OFF by default.
- Offline-first operation. No account or internet required.
- Currency, theme and settings.

## Engineering rules
- Prioritize correctness, reliability and data safety.
- Support low-end Android phones and ARM64 development environments.
- Avoid unnecessary dependencies and large libraries.
- Do not add x86-only binaries.
- Use clear architecture and maintainable Kotlin code.
- Add automated tests for financial calculations and critical operations.
- Configure Android Lint, Detekt and ktlint.
- Never store money using floating-point types.
- Never delete user data without explicit confirmation.
- Do not use fake data in production functionality.

## Development workflow
- Work in small, verifiable stages.
- Inspect existing files before changing them.
- Do not overwrite existing work unnecessarily.
- Run relevant tests after each implementation stage.
- Fix errors before moving to the next stage.
- Explain important decisions in simple English.
- Do not generate the entire application in one uncontrolled operation.
- Do not claim a build or test succeeded without verifying it.
- Keep Git checkpoints at completed stages.

