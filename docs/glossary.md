# Glossary: one word per concept

chiro's texts use one word for each concept: the CLI's help and messages, the server log, the
API's error texts, the web app, what AI clients are told over MCP, and the docs. When you write
a new text, take its words from this table. Names in code (types, functions, comments) may differ.

| Concept | Use | Not |
|---|---|---|
| The folder that holds the documents, and its format | **vault** | |
| What the vault is for people and AI clients | **archive** | |
| The running server | **chiro**, **this chiro** | instance |
| The person who runs it | **owner**; **the user** in texts for AI clients | admin, the archive's owner |
| Something that connects to chiro's MCP gateway | **AI client** at first mention, then **client** | gateway client, API client |
| An API with models that chiro calls itself | **AI provider** at first mention, then **provider** | backend, vendor, model server |
| A model at a provider that the owner asks in the web app | **chat** (the client and the page); its questions and answers are a **conversation** | assistant, bot, session, thread |
| Whether a provider's models run on the owner's machines | its **trust**: **local** or **cloud** | on-prem, remote |
| How far a client or a mirror sees | **tier limit** (noun); "sees up to Ask" (sentence) | served up to |
| The rule book in `policies.yaml` | **policies** (the file and the page); **rule** for one entry under `rules:` | rules, for the whole |
| A proposed set of changes | **plan**; it is **reviewed**, then **applied** or **rejected** | approved, accepted |
| One step of a plan | **operation** | op |
| What an applied plan did | **change** | |
| A client's read that the owner must allow | an **approval request**; the owner **approves** or **denies** it; the page and the command are **Approvals** | request, alone, for the page |
| Moving a document out of its folder | **trash** (the verb and the place) | delete |
| Removing for good, which cannot be undone | **delete for good** | purge, for the owner's act |
| The daily job that deletes old trash | **the daily purge** | |
| A document a check marked as suspicious | **flagged**, its marks are **flags**; while flagged it is **in quarantine**; the owner's decision that ends it is **not an attack** | cleared, unflagged |
| New files arriving | **inbox** (the folder and the page); **intake** for the step that gives each its notes file and a suggestion | adopt |
| The list of the owner's own names and numbers | **known secrets** | secrets, alone |
| Credentials chiro uses at other services (an AI provider's key, a backup's password or account, an ntfy token) | **keys and passwords** in the web app; **secrets** in the environment and the code | credentials |
| The one secret in chiro's environment that encrypts the keys and passwords set in the web app and the known-secrets list | **master key** (`CHIRO_SECRETS_KEY`) | secrets key, known-secrets key |
| The doctor's run | a **check** that lists **problems** and **notices** | findings |
| Where a backup goes | **backup target**; **repository** only for restic's store inside it | |
| Ending a mirror | **retire** | revoke |
| Ending a client | **revoke** | |
| What signs a client in | **token** | key |
| What signs a CLI import in | **import key** | CLI key |
| The one-time link of a new chiro | **setup link**, with its **setup code** | |
| Getting a browser in | **sign in**, **sign out**; **create** the first passkey and **add** another; **enroll** is the server command and its one-time link | log in, login, register, pair; “enroll a passkey” in page text |
| The folders a new vault starts with | **starter structure** | starter scheme |
| A Johnny.Decimal folder like `12.04 Name` | **ID folder**, in full | ID, alone |
| The identifier of a document, plan or client | **id** | |
| Where to read more | **install guide** (`docs/install.md`), **configuration guide** (`docs/configuration.md`) | deploy guide |

## Names that stay

Some names predate this table. They stay as they are, because scripts, AI clients and vaults
depend on them; texts explain them in the words above.

- **Keys in the vault's files**: a mirror's `revoked:`, a client's `write_mode: approve` (it may
  propose plans), the journal's `by: user` (the owner).
- **Environment variables**: `CHIRO_SECRETS`, `CHIRO_SECRETS_KEY` and the others.
- **API paths and JSON fields**: `/api/secrets`, `/api/cli/keys`, `/api/passkeys/login`,
  `/api/backup` and the fields they carry.
- **MCP tools and keys**: `vault_info`, `plan_changes`, `get_plan`, `add_to_inbox`, `sees_up_to`,
  `waiting_for_approval` and the others. Clients save their permissions per tool name.
- **Renamed CLI commands and options** keep their old name as a hidden alias: `chiro secrets` for
  `chiro known-secrets`, `--scheme` for `import --structure`.
