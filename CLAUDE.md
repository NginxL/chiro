# chiro: notes for AI coding agents

chiro is a self-hosted, plain-file Johnny.Decimal document archive with one gate: every client,
AI or synced device, sees only what its tier allows, and every change it wants becomes a plan the
owner approves. The on-disk format is described in `docs/vault-format.md`, with JSON Schemas in
`docs/vault-format/schemas/`.

A contributor may keep personal, git-ignored instructions in `CLAUDE.local.md` beside this file.

## Hard rules

- **No real documents or personal data in git.** Tests, demos, docs and evals use the synthetic
  `sample-vault/` and invented values (names, IBANs, dates, addresses). Never copy a value from a
  real archive into the repository, not even a date or a folder name.
- **Never type tokens or passwords** into a command, a file or a form. The person you work for
  enters credentials themselves.
- A vault that is not a throwaway copy changes only through chiro (plans), never by editing its
  files directly.

## Build and test

- JDK 25 toolchain, Gradle wrapper. On Windows, set `JAVA_HOME` from the machine
  environment if the shell has none.
- `./gradlew ktlintFormat build` formats, compiles and runs every test.
- The search eval (`evals/search-questions.yaml`) must pass at least 35 of 37. The two
  questions marked `[ocr]` need the text of sample scans that have no text layer: they fail in
  the plain eval and pass in the one after OCR (37 of 37, when OCRmyPDF and Tesseract are
  installed).
- The web app (`web/`): `pnpm build` and `pnpm lint` there; `./gradlew build` bundles
  `web/dist` into the server. For the UI against a running server: `CHIRO_SERVER=http://localhost:8080
  pnpm dev`, and sign the browser in with a passkey from `chiro passkeys enroll VAULT --name NAME`
  (open the link on the dev server's port). Run it with the server's `CHIRO_DATA`, if it has one:
  without one, both keep passkeys in the vault's `.chiro/`.
- `./gradlew :tools:sample-vault-gen:run` rewrites `sample-vault/` from the starter scheme, for
  a private household with a job and a small business on the side. The signed PDF in
  `21.01 Nordlicht Software`, the scans and the images get new bytes on every run (and their
  notes files a new `sha256`); revert those you did not mean to change.
- The vault format is `docs/vault-format.md` plus the JSON schemas in `docs/vault-format/schemas/`.
  A format change updates both, the sample-vault generator and the release notes.

## Conventions

- One branch per piece of work, PR into `main`. Do not stack a PR on another PR's branch: if
  that branch outlives its merge, the stacked PR merges into it instead of `main`.
- Commit subjects: `area: what changed`, for example `search: rank titles above body text`.
- A change that departs from how chiro works today is discussed in an issue first.
- Code, docs and commit messages are in English. The starter scheme and the sample vault are
  German, as chiro's first users are.
- Contributions are accepted under the terms in [CONTRIBUTING.md](CONTRIBUTING.md).
