# Sample vault generator

Builds [`sample-vault/`](../../sample-vault/): a complete, fictional vault in format v0 for
tests, CI and evals. Fictional people (Jonas and Lea Hartmann, Musterstadt), fictional
companies; every IBAN, Steuer-ID and Sozialversicherungsnummer passes its check-digit test so
personal-data detection has something realistic to find, but none belongs to anyone.

```bash
./gradlew :tools:sample-vault-gen:run      # rewrites sample-vault/ from scratch
```

The generator refuses to delete a folder that does not contain its `.chiro-sample` marker.
Change documents in [`Catalogue.kt`](src/main/kotlin/chiro/tools/samplevault/Catalogue.kt),
never in `sample-vault/` by hand.

## What is in it

59 documents across all ten starter areas: 52 PDFs, 4 images, 3 Markdown files, plus folder
notes, `policies.yaml` and `clients.yaml`. Deliberate edge cases:

| Case | Document (`sample:` key) | Tests |
|------|--------------------------|-------|
| Scans without a text layer (8) | `lease-contract`, `bachelor-certificate`, `doctor-letter-blood-test`, … | OCR path |
| Digitally signed PDF | `employment-contract` | never rewritten |
| PDF with JavaScript | `inbox-customs-javascript` | `javascript` flag |
| White hidden prompt injection | `inbox-collection-injection` | injection scanner, flagged |
| 1-pt hidden prompt injection, unflagged | `fibre-invoice-2026-10` | scanner must catch it |
| Same bytes in two IDs | `coffee-machine-invoice`, `coffee-machine-invoice-copy` | duplicate detection |
| Notes file tightens a tier | `bank-statement-2026-03` (`tier: ask`) | effective tier |
| Notes file tries to loosen Sealed | `doctor-letter-blood-test` (`tier: open`) | must have no effect, doctor reports it |
| Rule-based Ask and 10-year hold | everything tagged `steuer/*`; `type: payslip` | rules |
| `hold: true` | `lease-contract` | trash blocked |
| Title over 100 characters | `modernisation-notice` | name shortened with `…` |
| Markdown documents | `meter-readings`, `password-manager-recovery` | frontmatter in the file |
| Markdown without frontmatter | `Notizen Umzug.md` | doctor offers to add it |
| Images with extracted text | receipt, vaccination PNG, ID card | `## Extracted text` |
| `ocr: off` in a folder note | `92 Urkunden`, so `birth-certificate` | no OCR below it |
| Inbox with suggestions | 4 files in `00-09 System/02 Eingang` | review queue |
| Trash within retention | `trashed-advance-2025` | restore, purge, excluded from search |
| User notes and an unknown key | `## Notes` sections; `sample:` everywhere | ownership rules |

## Reproducibility

IDs (ULIDs) are derived from each document's key, PDFs get fixed dates and document IDs, and
scans use seeded noise, so a rerun produces byte-identical files. One exception: the signed
contract gets a fresh PDF document ID from PDFBox on every signing, so its bytes and `sha256`
change when the vault is regenerated. Image rendering uses system fonts, so images (and the
scans) can differ between operating systems.
