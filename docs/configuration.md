# Configuring chiro

This is the list of everything chiro reads. Where each setting lives follows one rule:

- **The environment** (`.env` beside `compose.yaml`, or `--env-file` with `docker run`) says how this
  container is wired, and holds one secret, chiro's master key. A change takes effect at the next
  `docker compose up -d`; a plain restart keeps the old settings.
- **The web app** holds what you decide while using chiro, and a change takes effect at once. Rules
  for the archive are stored in the vault's system folder, so they move with the vault and are in
  its backups. Settings that name places on this server are stored in chiro's data folder, and so
  are the keys and passwords you set there, encrypted with the master key.
- **chiro itself** keeps what it makes: passkeys (public keys only), sessions, the hashes of client
  tokens, the setup code and one-time keys. It never asks you for these. Where each of its files
  goes is below, in "What chiro keeps for itself".

Every setting has one source. A test fails when the code reads a variable this page does not name.

## The environment

### Compose only

compose.yaml reads these to start the containers. chiro gets them too, as part of `.env`, but
ignores them.

| Variable | Default | What |
|---|---|---|
| `CHIRO_TAG` | `release` | The image tag. `release` moves with every release; a version such as `1.2.0` or `1.2` stays put; `main` follows every change and is for testing. |
| `CHIRO_WEB_PORT` | `8090` | The port on this server for the container's 8080. |
| `CHIRO_VAULT_DIR`, `CHIRO_DATA_DIR` | `./vault`, `./data` | The folders on this server for `/vault` and `/data`. |
| `CHIRO_UID`, `CHIRO_GID` | `1000` | The user chiro runs as. It must own both folders. The image alone (`docker run` without `--user`) runs as 99:100. |
| `CHIRO_MEMORY` | `2g` | chiro's memory cap. Its JVM takes half. |
| `CHIRO_ENV_FILE` | `.env` | The file chiro reads its settings from. Several instances beside one `compose.yaml` each name their own. |
| `CHIRO_OLLAMA_MEMORY` | `2g` | The `ollama` companion's memory cap. |
| `COMPOSE_PROFILES` | – | The companions to run: `ollama`, `pii`, `ntfy`. |
| `NTFY_BASE_URL`, `NTFY_PORT` | –, `8095` | The `ntfy` companion's address for phones, and its port. |
| `NTFY_PHONE_HASH` | – | The bcrypt hash of the phone's ntfy password, in single quotes. |
| `TZ` | `UTC` | The time zone for backup times, trash days and holds, and the dates chiro writes. |

### Wiring

| Variable | Default | What |
|---|---|---|
| `CHIRO_PUBLIC_URL` | – | Where browsers reach chiro: https with a name. Passkeys need it, and so do the links in pushes and `/connect`. Clients' upload links use it too; without it, the address the client reached chiro at. |
| `CHIRO_COMPANIONS` | compose sets it from `COMPOSE_PROFILES` | The companions that run beside chiro. chiro then uses `http://ollama:11434`, `http://pii:3000` and `http://ntfy/chiro`, unless the variable below names another address. |
| `CHIRO_OLLAMA_URL` | the `ollama` companion, else off | Ollama, for search by meaning. chiro pulls its model into it. |
| `CHIRO_EMBED_MODEL` | `embeddinggemma` | The embedding model. Changing it embeds the vault again. |
| `CHIRO_EMBED_MIN_SIMILARITY` | the model's own | Advanced: below this similarity, a vector match alone is not a hit. |
| `CHIRO_PII_URL` | the `pii` companion, else off | The PII service (`ghcr.io/verbindolai/chiro-pii`), for redaction and the injection scanner. Without it, cloud clients get Open documents only. Built and measured for German documents; other languages are found less reliably, and the known-secrets list catches your own names and numbers in any language. |
| `CHIRO_NTFY_URL` | the `ntfy` companion, else off | An ntfy topic URL for pushes: approvals, failed backups, paused mirrors. |
| `CHIRO_OCR` | `on` | `off` turns OCR off everywhere: the inbox's background OCR, imports, the OCR page and `chiro ocr`. |
| `CHIRO_OCR_JOBS` | `1` | How many pages OCR reads at a time. |
| `CHIRO_OCR_LANGUAGES` | `deu+eng` | Tesseract's languages, joined with `+`. The image has German (`deu`) and English (`eng`). For another language, build a small image on top: `FROM ghcr.io/verbindolai/chiro:release`, `USER root`, `RUN apt-get update && apt-get install -y --no-install-recommends tesseract-ocr-fra && rm -rf /var/lib/apt/lists/*`, `USER 99:100`; then set `CHIRO_OCR_LANGUAGES=fra+eng`. |
| `CHIRO_SERVER_OPTS` | `-XX:MaxRAMPercentage=50` (image) | The server's JVM options. |

### Keys and passwords

chiro's environment needs one secret: `CHIRO_SECRETS_KEY`, the master key. Every other key and
password below is set in the web app where it is used (AI providers, the Backups page and its
wizard, the Mail page, the setup's phone step) or on the Server page, which lists them all. chiro keeps them in
`/data/secrets.age`, encrypted with the master key. They are write-only: the web app shows where
each comes from and when it changed, never a value. Every change is a record in the audit log
(`tool: secret`, without the value) and a push to your phone.

Each can still be set in the environment under the name below, as `NAME` or as `NAME_FILE`, a file
that holds the value (Docker or Kubernetes secrets). A value in the environment counts first: the
web app shows it as set in the environment, and a value set in the web app waits until the
variable is gone. If both `NAME` and `NAME_FILE` are set, or the file cannot be read or is empty,
chiro uses none of them, not the web app's either, and says why in its log and on the Server page.
A key or password never goes into the vault, a log line, an answer of the API, the audit log or a
push.

| Variable | What |
|---|---|
| `CHIRO_SECRETS_KEY` (`_FILE`) | chiro's master key, an age identity. It encrypts the keys and passwords set in the web app and the known-secrets list, and only the environment sets it. Make it with `chiro keygen`: `docker compose exec -T chiro chiro keygen >> .env`, then `docker compose up -d`. Keep a copy offline, and never put it in the vault or the data folder. Without it nothing can be set in the web app; when it does not open `secrets.age` (another key, a damaged file), chiro uses none of the file's values, refuses to change it, and the Server page says what to do. Nothing that needs the known-secrets list is sent while the key cannot be used. |
| `CHIRO_NTFY_TOKEN` (`_FILE`) | The access token for the ntfy topic, for a server with accounts. With the `ntfy` companion it stays in `.env` (`tk_` and 29 letters or digits), since the ntfy container reads it from there too. |
| `ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN` (`_FILE`) | The key of the built-in AI provider, Anthropic's API. The cloud classifier, which you turn on in Clients, uses it unless you give it another provider, and so does a chat at Anthropic. |
| `CHIRO_AI_<ID>_KEY` (`_FILE`) | The key of an AI provider you added on the AI providers page: its id in capitals, with `_` for `-`. For the provider `openrouter` it is `CHIRO_AI_OPENROUTER_KEY`, for `lm-studio` `CHIRO_AI_LM_STUDIO_KEY`. A model on your own machine, such as Ollama, usually needs none. Pointing a provider at another address clears the key set for it in the web app. |
| `CHIRO_MAIL_<ID>_PASSWORD` (`_FILE`) | The password of a mail account you added on the Mail page: its id in capitals, with `_` for `-`. For the account `post` it is `CHIRO_MAIL_POST_PASSWORD`. Use an app password where your provider offers one. Pointing an account at another server or login clears the password set for it in the web app. |
| `CHIRO_BACKUP_PASSWORD` (`_FILE`) | The password of every backup repository. Set it before the first backup; without it, backups are not encrypted. Keep a copy offline: no backup can be restored without it. restic opens a repository only with a password it knows: to change it, give each repository the new one with `restic key passwd` first. |
| `RESTIC_REST_USERNAME`, `RESTIC_REST_PASSWORD` | The account of the REST server backup target. |
| `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` | The keys of the S3 backup target. Its region is a field on the Backups page. For Backblaze B2 through its S3 API: the application key's ID and the key. |
| `RCLONE_CONFIG_<NAME>_TYPE`, `RCLONE_CONFIG_<NAME>_<OPTION>` (no `_FILE`) | An rclone remote for a backup target, defined the way rclone reads it: its type, and each of its options. The Backups wizard sets them; in the environment, pCloud is `RCLONE_CONFIG_PCLOUD_TYPE=pcloud`, `RCLONE_CONFIG_PCLOUD_TOKEN` (the line `rclone authorize "pcloud"` prints, in `.env` in single quotes) and, for an account in the EU, `RCLONE_CONFIG_PCLOUD_HOSTNAME=eapi.pcloud.com`. |

Backups can go to several targets at once: folders on this server's disks, at most
one REST server and one S3 target, since these variables keep restic's own names and so hold one
account of each kind, and one target for each rclone remote. The Backups page adds a target by
its kind and shows only the keys and passwords that kind needs, set or not, or for rclone the
remotes chiro knows. It does not add the target while one of them is missing. A change to one of
them applies at once, and is refused while a backup or a check runs. chiro passes each restic run
only its own target's values, from the environment or the web app, and removes every other secret
from restic's environment.

An rclone remote's variables are all rclone's: its options that are no secret (pCloud's host) are
here too, and none has a `_FILE` form, since some of rclone's options end in `_FILE` and hold a path.
A run gets only its own remote's `RCLONE_CONFIG_<NAME>_…` variables. Every other `RCLONE_` variable
(rclone's flags, another remote's, `RCLONE_CONFIG_PASS`) reaches no run; chiro names each at start.
rclone gets no config file (chiro sets `RCLONE_CONFIG` to `/dev/null`, so it keeps its config in
memory), and writes nothing back: a token it refreshes lasts for the run. pCloud's tokens do not
expire.

### Paths

The defaults fit the image. Change them only to run chiro outside a container, or to put one of
these folders on another disk.

| Variable | Default | What |
|---|---|---|
| `CHIRO_VAULT` | `/vault` (image) | The vault. |
| `CHIRO_DATA` | `/data`, when chiro can write it | chiro's data folder (see "What chiro keeps for itself"). When it is set and missing, chiro makes it. `CHIRO_IMPORTS`, `CHIRO_MIRRORS`, `CHIRO_SECRETS`, `CHIRO_RESTORE_CHECK_DIR` and `RESTIC_CACHE_DIR` default to folders in it. |
| `CHIRO_PORT` | `8080` (image) | The port inside the container. |
| `CHIRO_IMPORT_SOURCE` | `/import` if mounted | A folder on the server to import from. |
| `CHIRO_IMPORTS` | `/data/imports` | Uploads that wait for their plans. |
| `CHIRO_MIRRORS` | `/data/mirrors` | The mirrors' folders. |
| `CHIRO_SECRETS` | `/data/known-secrets.age` | The known-secrets list, encrypted. |
| `CHIRO_RESTORE_CHECK_DIR` | `/data/restore-check` | Where test restores go for a while, a folder per target, one restore at a time. It needs about the vault's size free. |
| `RESTIC_CACHE_DIR` | `/data/restic-cache` (image) | restic's cache. |
| `CHIRO_RESTIC` | `restic` | restic's binary. |
| `CHIRO_RCLONE` | `rclone` | rclone's binary, for rclone backup targets; restic starts the same one. |
| `CHIRO_BACKUP_HOST` | `chiro` | The host name in snapshots. |

chiro sets `RESTIC_REPOSITORY` and `RESTIC_PASSWORD_FILE` for restic itself, and for an rclone
target `RCLONE_CONFIG` and the remote's variables. For restic, chiro
removes `RESTIC_PASSWORD`, `RESTIC_PASSWORD_COMMAND` and `RESTIC_REPOSITORY_FILE`, so only chiro's
own settings open the repository.

### Set by the build

`CHIRO_VERSION` and `CHIRO_COMMIT` come from the image and are shown at `/version`.

## The web app

| Setting | Page | Stored in |
|---|---|---|
| Tiers, the default tier, rules, trash, bulk brake, `search_model` | Policies | `00-09 System/01 Chiro/policies.yaml` |
| AI clients: their limits, whether they propose plans or add to the inbox; the cloud classifier, its provider and model, on or off; chats: their provider and model, their limit, whether they propose plans | Clients | `00-09 System/01 Chiro/clients.yaml` (tokens only as SHA-256) |
| Mirrors: name, tier, areas, sync tool | Mirrors | `00-09 System/01 Chiro/mirrors.yaml` |
| A folder's tier, `ocr: off`, `backup: exclude` | Vault, the folder's settings | the folder note |
| What backups leave out | (a text file) | `00-09 System/01 Chiro/backup.ignore` |
| Backups: the targets, and for all of them the times, how long snapshots stay, the checks | Backups | the `backup` part of `/data/settings.json` |
| AI providers: name, kind, address, trust, monthly budget in tokens, prices for an estimate | AI providers | the `ai` part of `/data/settings.json` (never a key) |
| Mail accounts: name, server, login, folders and their rules, senders, the daily limit; how often chiro looks at them | Mail | the `mail` part of `/data/settings.json` (never a password) |
| How many days a chat's conversations are kept (7 unless you say otherwise; 0: until you remove them) | Chat | `chatRetentionDays` in the `ai` part of `/data/settings.json` |
| Your names, IBANs, addresses | Known secrets | `/data/known-secrets.age`, encrypted with `CHIRO_SECRETS_KEY` |
| Keys and passwords: AI providers' keys, the backups' password and accounts, rclone remotes, mail accounts' passwords, an ntfy token | AI providers, Backups, Mail, Setup, Server | `/data/secrets.age`, encrypted with `CHIRO_SECRETS_KEY` (write-only: never shown again) |
| Passkeys and signed-in browsers | Passkeys | `/data/passkeys/`, `/data/sessions/` |
| How far the first setup has come | Setup | `/data/setup.json` |

## What chiro keeps for itself

chiro keeps its own files in three places. Three questions decide where a file
goes:

1. Does the archive need it to be the same archive on another server? Then it goes in **the
   system folder**, `00-09 System/01 Chiro/`. That folder is in the vault and in every backup.
2. Can chiro make it again from the vault, or does it end on its own anyway? Then it goes in
   **the cache**, the vault's `.chiro/`. The cache is not in backups, and deleting it is always
   safe.
3. Everything else belongs to this server and goes in **the data folder**, `/data`
   (`CHIRO_DATA`). There is one per instance, and it is not in backups.

| Place | What | Losing it costs |
|---|---|---|
| `00-09 System/01 Chiro/` | `policies.yaml`, `clients.yaml`, `mirrors.yaml`, `backup.ignore`; the journal, undo and audit logs | the archive's rules and history: restore it from a backup |
| `/data` | `settings.json` (backups, AI providers, mail accounts), `secrets.age` (the keys and passwords set in the web app), `known-secrets.age`, `passkeys/`, `sessions/`, `cli-keys/`, `setup.json`, `backup.json`; the folders `mirrors/`, `imports/`, `restic-cache/`, `restore-check/`; `chat/`, the conversations of the Chat page, which hold the document text their models were given; `ai-usage.json`, the tokens each AI provider's calls used, month by month; `mail.json`, how the mail accounts stand (how far each folder is read, the day's counts, what was left and why, and hashes of the mails taken, so that none comes in twice), and `mail/`, where a mail's files wait while chiro reads them, emptied at every start | You are signed out until you run `chiro passkeys enroll` in the container. You set backups, AI providers and mail accounts again on their pages, with their keys and passwords (the backups' password from your offline copy). chiro starts each mail folder anew: with the next mail, or from its first where "Also the mail already in it" is ticked; a file the vault holds is not taken twice. You copy `secrets.age` and the known-secrets list back, with the same master key, or enter them again. Mirrors fill themselves again. The conversations are gone. The month's token counts start at zero, and with them each provider's budget. The archive is not touched. |
| `.chiro/` | the search index, embeddings, extracted text, thumbnails, the PII and injection results, plans and approvals that wait, OCR results that wait for their plan, what the classifier and the chats' models were sent and what came back (30 days) | Time: chiro builds it again. Waiting plans and approvals end as if they had expired. |

Deleting `.chiro/` never signs you out and never forgets a setting.

**Without a data folder**, chiro keeps `settings.json`, `passkeys/`, `sessions/`, `cli-keys/`,
`setup.json`, `backup.json`, `ai-usage.json`, `mail.json` and `chat/` in `.chiro/`. That happens when `CHIRO_DATA` is not set and `/data`
is missing, not writable, or, in a container, not mounted: for example with the CLI on a laptop. Deleting `.chiro/` then signs
you out. Mirrors are off, and imports, test restores and mail that is being read use the temporary folder. chiro says
which case it is in at start, and the Server page shows the data folder. Each instance needs a
data folder of its own; two instances must never share one.

## Coming from a version before 1.0

A new installation can skip this.

**No longer read.** chiro no longer reads `CHIRO_BACKUP_REPOSITORY`, `CHIRO_BACKUP_AT`, `CHIRO_BACKUP_KEEP`,
`CHIRO_BACKUP_CHECK_DAYS`, `CHIRO_RESTORE_CHECK_DAYS` or `CHIRO_BACKUP_SETTINGS`. Backups are set
on the Backups page alone. Nor does it read `AWS_DEFAULT_REGION`: an S3 target's region
is a field on the Backups page, which chiro passes to restic under that name. Nor does it
read `B2_ACCOUNT_ID` or `B2_ACCOUNT_KEY`: Backblaze B2 is an S3 target, with B2's S3 endpoint
(`https://s3.<region>.backblazeb2.com`) and its key as `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`;
chiro keeps the old names out of restic's runs. If one of these is still set, chiro warns
at start.

**Moving in.** An instance that gets a data folder moves these files out of `.chiro/` at its
first start, and signs nobody out. An older `/data/backup-settings.json`, or a single backup
repository, is moved into `/data/settings.json` once.
