# Installing chiro

This guide installs chiro on a home server with Docker Compose, or with plain `docker run`. It
assumes you know your server's shell and its Docker, not chiro. What you do with it
once it runs (passkeys, AI clients, chats, approvals, restores, mirrors) is in
[operations.md](operations.md).

What you get: one container that serves the web app, the AI gateway (`/mcp`) and the approval
pages, watches your vault folder, and does OCR, search, backups and mirrors itself. Everything
else is optional and can come later. Every setting chiro reads is listed in
[configuration.md](configuration.md).

## 1. What you need

- **Docker** with Compose 2.24 or newer, on a server that is always on. The images are built for
  amd64 (x86-64) and arm64: a Raspberry Pi 4 or 5 with a 64-bit OS, an Apple Silicon Mac, an ARM
  server or NAS.
  Memory: 2 GB for chiro. The optional PII service uses about 2 GB more and is capped at 3.5 GB; the
  optional Ollama companion is capped at 2 GB. Two CPU cores are enough.
- **Two empty folders**: the vault, where your documents will live as plain files, and chiro's data
  folder outside it, for what belongs to this server: your passkeys, the backup settings, the
  mirrors, and the keys and passwords you set in the web app, encrypted. chiro must own both: the user in `CHIRO_UID` and `CHIRO_GID` (1000:1000 unless you set
  them). Documents you already have do not go into the vault folder by hand: mount their folder
  read-only at `/import` and import it in the setup (step 5).
- **An https address with a name.** The web app signs you in with passkeys (Face ID, a fingerprint,
  Windows Hello or a security key), and browsers allow passkeys only on https with a name, or on
  `localhost`. The easiest way is [Tailscale](https://tailscale.com) with `tailscale serve`, which
  gets a certificate for the server's tailnet name; a reverse proxy you already run works as well
  (step 4). Choose the address before the setup: a passkey works only at the name it was made for.
- **The images** `ghcr.io/verbindolai/chiro:release` and, for the optional PII service,
  `ghcr.io/verbindolai/chiro-pii:release`. Both are public; no login is needed.

## 2. Install with Docker Compose

The repository's [`docker/compose.yaml`](../docker/compose.yaml) runs chiro and, as profiles, its
companions; [`docker/.env.example`](../docker/.env.example) holds every setting you are likely to
need. Each release also carries both as files. In a folder of their own:

```bash
mkdir chiro && cd chiro
curl -fsSLO https://raw.githubusercontent.com/verbindolai/chiro/main/docker/compose.yaml
curl -fsSL -o .env https://raw.githubusercontent.com/verbindolai/chiro/main/docker/.env.example
mkdir -p vault data
docker compose up -d
```

chiro runs as user 1000. If `id -u` prints 1000, the folders are yours and it works. Otherwise
either `sudo chown 1000:1000 vault data`, or put your own numbers into `.env` as `CHIRO_UID` and
`CHIRO_GID` (`id -u`, `id -g`). Do not run it as 0 (root). A folder chiro cannot write is named in
its log at start.

`.env` holds every setting: chiro reads it whole, and compose takes the image tag, the port, the
folders and the memory caps from it. It holds one secret, chiro's master key (below); every other
key and password is set in the web app. Leave `compose.yaml` as it is: a backup disk or an import folder is a mount, in a file
`compose.override.yaml` beside it, which Compose reads by itself (step 6). After a change, run
`docker compose up -d` again; a plain restart keeps the old settings.

Run every `docker compose …` command in the folder that holds `compose.yaml`.

**Without Compose**, one `docker run` does the same for chiro alone, with the same `.env`:

```bash
docker run -d --name chiro --restart unless-stopped --user 1000:1000 -m 2g -p 8090:8080 \
  --env-file .env -v "$PWD/vault:/vault" -v "$PWD/data:/data" ghcr.io/verbindolai/chiro:release
```

The companions then run as containers of their own on a shared network (step 7), and every
`docker compose exec chiro` below is `docker exec -it chiro`, every `docker compose logs chiro` is
`docker logs chiro`.

### The master key

chiro's environment holds one secret: its master key. It encrypts the keys and passwords you set
in the web app (an AI provider's key, the backups' password and a target's account, an ntfy token)
and the known-secrets list, in the data folder. Make it once chiro runs, appended to `.env` without
showing it, and start chiro again:

```bash
docker compose exec -T chiro chiro keygen >> .env
docker compose up -d
```

(Without Compose: `docker exec chiro chiro keygen >> .env`, then run the container again.)

Keep a copy of the key offline, in your password manager or on paper: without it, nothing set in
the web app can be read, and a new server needs it to open a copy of the data folder. It is never
in the vault, the data folder or a backup. As a Docker secret, set `CHIRO_SECRETS_KEY_FILE` instead.
Until chiro has the key, the web app says how to make one wherever a key or password would be set.

A key or password can still come from `.env` (or a Docker secret, as `NAME_FILE`), under the names
in [configuration.md](configuration.md#keys-and-passwords): one set there counts first, and the web
app shows it as set in the environment. That is how deployments from before the web app could
keep keys work unchanged.

## 3. Is it running?

```bash
curl http://localhost:8090/health          # {"status":"ok"}
docker compose logs chiro | tail -20
```

The log says which services it found ("OCR: …", "Search: …", "Backups: …") and, on a new
instance, a setup link (step 5).

**The log says "holds files but is no chiro vault".** The folder mounted at `/vault` has files but
no `00-09 …/01 …/policies.yaml`. chiro has not changed it, and serves no vault until it gets one.
Mount an empty folder at `/vault`, this one read-only at `/import`, run `docker compose up -d` and
import it in the setup (step 5). `/health` stays `ok` in this state; `/api/status` says
`"vault": false`.

## 4. An https address

**With Tailscale** on the server, and **HTTPS Certificates** turned on in the tailnet's DNS settings:

```bash
tailscale serve --bg --https=8443 http://127.0.0.1:8090
tailscale serve status
```

chiro is then at `https://<server>.<tailnet>.ts.net:8443`, for every device in your tailnet. (The
certificate makes the server's tailnet name public in the Certificate Transparency logs, as every
Let's Encrypt certificate does; nothing behind it.)

**With a reverse proxy** you already run, proxy your https name to `http://127.0.0.1:8090`. Caddy:
`chiro.example.org { reverse_proxy 127.0.0.1:8090 }`. nginx: `proxy_pass http://127.0.0.1:8090;`
with `client_max_body_size 200m;`, since a photo or a file from the phone goes up in one request of
up to 200 MB. chiro reads its address from `CHIRO_PUBLIC_URL`, not from forwarded headers.

Put exactly that address into `CHIRO_PUBLIC_URL` and start chiro again with `docker compose up -d`.
If the address changes later,
the passkeys made at the old one stop working there: make a new one with `chiro passkeys enroll`
(step 5).

**Only to look at chiro** on the computer Docker runs on: leave `CHIRO_PUBLIC_URL` empty and open
`http://localhost:8090`. A passkey made there works only there.

## 5. First setup in the browser

At its first start on an empty vault folder, chiro logs the setup link last, on a line of its own:

```bash
docker compose logs chiro | grep -A5 'Setup:'
```

Open the link at the https address. It makes
your first passkey, which makes you the owner, and works only until then; every start makes a new
one, so take the newest. Whoever opens it first becomes the owner, so do it right away.

The page then makes the vault: a starter structure in German or English, only the System area, or
an import of a folder you already have, from the browser or from a folder on the server mounted
read-only at `/import` (in `compose.override.yaml`: `- /path/to/old:/import:ro` under `volumes`). A laptop can send a folder with chiro's CLI too
([operations.md](operations.md#importing-a-folder-from-a-laptop); the CLI is built from this
repository and needs Java 25). After that, its **Setup** page goes through the rest, each step
skippable: the tiers, the services, your phone, an AI client and backups. The Overview keeps a
checklist until they are done or you hide it.

On a phone, open the https address and install chiro on the home screen. Installed from Chrome on
Android, it appears in the system's share menu: a scanner app's PDF or a mail's attachment goes from
there into the inbox once you tap **Add to the inbox**. Safari on iPhone and iPad has no share menu
entry for web apps; there you add files and photos on the Inbox page.
[operations.md](operations.md#sharing-to-chiro-from-another-app) says more.

A folder that already holds a chiro vault (a restored backup, or one made with `chiro init`) gets no
setup link: the log's last line says `Sign-in: no passkey yet`, and its first passkey comes from the
shell, `docker compose exec chiro chiro passkeys enroll /vault --name Laptop`, which prints a link
valid for ten minutes. A folder that holds other files is no vault: chiro writes nothing into it, serves
no vault, and its log and the web app say so. Mount an empty folder at `/vault` instead, and the one
with your files read-only at `/import`, where the setup imports it from. An empty folder may hold
`lost+found` and the files an operating system leaves (`.DS_Store`, `Thumbs.db`).

## 6. Backups

The vault is only files, so backing the folder up backs up everything. chiro does it with restic,
every night, and tells you when it fails. You set it up in the web app.

**Decide about a password first.** Without the backups' password, chiro makes backup repositories
without a password: whoever can read the backup disk or bucket can read your documents. To encrypt
them, set it before the first target: on the **Backups** page under **For every target**, or in
the wizard's access step (it needs the master key, step 2). Keep a copy away from the server:
without it no backup can be restored, and chiro never shows it again. One password serves every
target. (In the environment it is `CHIRO_BACKUP_PASSWORD`.) Without one, every page shows a warning bar for each target off the
server until you dismiss it.

The one step outside the web app is to let the container see a disk:

1. A folder on another disk than the vault, owned by the user chiro runs as (1000:1000 unless you
   set `CHIRO_UID`): for example a second disk, or a USB disk.
2. Mount it into chiro once: a file `compose.override.yaml` beside `compose.yaml`, then
   `docker compose up -d`. It appears as `/backup`:

   ```yaml
   services:
     chiro:
       volumes:
         - /mnt/backup:/backup
   ```

3. In the web app, **Backups**, **Set up backups**: **A disk**, and pick the place (chiro offers
   `/backup/chiro`). **Start backups**: chiro makes the repository and backs up at once, and a test
   restore later checks every document against its notes file. chiro refuses a folder on no mounted
   disk. When and how long snapshots stay is set once, under **For every target**.

Backups can go to several targets at once: more folders, a server elsewhere, at most one of each
kind (REST server, S3-compatible), and clouds through rclone (below). Add it the same way; the page
asks for its address or bucket, then for its account: a REST server's user and password, an S3
bucket's access key ID and secret key. chiro keeps them encrypted and never shows them again (in
the environment, they are restic's names: `RESTIC_REST_USERNAME` and `RESTIC_REST_PASSWORD`,
`AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`). Backblaze B2 is an S3-compatible target, as
restic's docs advise: the endpoint `https://s3.<region>.backblazeb2.com` (the bucket's page at
Backblaze shows it), the bucket, and the application key's ID and the key. A target off the server asks you to confirm and sends a push; so does
turning one off or removing it. Removing a target keeps its repository.

### To a cloud through rclone (worked example: pCloud)

restic reaches pCloud, Google Drive, OneDrive, Dropbox, WebDAV and many more through rclone, which
is in the image. The Backups page defines the remote, the way rclone reads it, and keeps its token
encrypted. For pCloud:

1. On a computer with a browser, [install rclone](https://rclone.org/downloads/) and run
   `rclone authorize "pcloud"`. Sign in to pCloud in the browser that opens and allow rclone. rclone
   prints a line between `Paste the following into your remote machine --->` and `<---End paste`:
   `{"access_token":"…","token_type":"bearer","expiry":"0001-01-01T00:00:00Z"}`. That is the token. It
   opens your whole pCloud, so keep it like a password. It does not expire.
2. In the web app, **Backups**, **Add a target**: **pCloud**. Paste the token into the token field
   and save: chiro defines the remote `pcloud` with it.
3. Set **Host name** to `eapi.pcloud.com` if your account is in pCloud's EU region; leave it unset
   for the US region. rclone authorize does not say which; pCloud's web app does: signed in at
   `e.pcloud.com`, the account is in the EU; at `my.pcloud.com`, in the US. With the wrong one,
   pCloud refuses the token ("Invalid 'access_token' provided"), and the page shows pCloud's words.
4. **Continue**, a folder in it such as `Backups/chiro`, and **Start backups**: chiro makes the
   repository and backs up at once. Before restic, rclone looks at the remote once; when pCloud
   refuses it, the page says why at once instead of waiting for restic.

The same remote can come from chiro's environment instead, in `.env` with the token in single
quotes so the JSON stays whole; the page then offers it:

```bash
RCLONE_CONFIG_PCLOUD_TYPE=pcloud
RCLONE_CONFIG_PCLOUD_TOKEN='{"access_token":"…","token_type":"bearer","expiry":"0001-01-01T00:00:00Z"}'
RCLONE_CONFIG_PCLOUD_HOSTNAME=eapi.pcloud.com
```

Google Drive, OneDrive, Dropbox, an SFTP or WebDAV server and the other services
[rclone knows](https://rclone.org/overview/) work the same way: `rclone config` on your computer makes the remote,
`rclone config show <name>` prints its options, and the wizard's **Another service** takes its
name, its type and each option (in the environment, `RCLONE_CONFIG_<NAME>_<OPTION>`, in
capitals). Passwords stay as rclone obscured them. A backup gets only its own remote's variables; rclone's
other variables are not passed on, and chiro names them in its log at start. rclone keeps no config
file in chiro: a token it refreshes lasts for the run, and the next run refreshes it again. A service
whose refresh token works only once is not supported for now.

To restore from a cloud, use restic with rclone on any computer where that remote is set up:
`restic -r rclone:pcloud:Backups/chiro snapshots`, then `restic restore` as below.

### Restoring, and a password added later

To restore, use restic from any machine that reaches the backup disk: `restic -r /backup/chiro
snapshots`, then `restic restore <id> --target <empty folder>`, and point a chiro at the restored
folder ([operations.md](operations.md#restoring) has the details). For repositories without a
password, add `--insecure-no-password` to each command.

Backups made without a password can get one later, one for every repository: give each the new
password with `docker compose exec chiro restic -r /backup/chiro --insecure-no-password key passwd`
(you type it), then set the same one as the backups' password on the **Backups** page. To change a
password, do the same without `--insecure-no-password` first: restic opens a repository only with
a password it knows, so a target whose repository does not know the new one fails until it does.

Not in the backup: chiro's data folder. It holds what belongs to this server: your passkeys and
signed-in browsers, the backup settings and how the backups stand, the keys and passwords set in
the web app and the known-secrets list (both encrypted with the master key; keep it offline), the
mirrors' folders and uploads that wait. Losing it never touches the archive. On a new server,
enroll a passkey with `chiro passkeys enroll` in the container, set the backups again, and copy
`secrets.age` and the known-secrets list back with the same master key, or set them again (the
backups' password from your offline copy); the mirrors fill themselves again. [configuration.md](configuration.md#what-chiro-keeps-for-itself)
says which file is where.

## 7. Optional services

Each is off until you turn it on; the Setup page's **Services** step shows which are on. With
Compose, the companions run beside chiro as profiles: one line in `.env`, such as
`COMPOSE_PROFILES=ollama,pii`, and chiro finds them by itself. Without Compose (or for a service
elsewhere, or one several instances share), set its address instead.

| Service | What it adds | With Compose | Otherwise |
|---|---|---|---|
| Semantic search | search by meaning, not only words | profile `ollama` | `CHIRO_OLLAMA_URL` to an [Ollama](https://ollama.com); chiro gets its model (`embeddinggemma`, 0.6 GB, under the Gemma Terms of Use) into it by itself |
| PII detection | redacted text for cloud AI clients beyond Open documents | profile `pii` (3.5 GB of memory; its models download at the first start) | `CHIRO_PII_URL` to a container of `ghcr.io/verbindolai/chiro-pii`, such as `http://chiro-pii:3000` |
| Pushes | approvals, failed backups, paused mirrors and a mail account that fails or is held back reach your phone | profile `ntfy`, with `NTFY_BASE_URL`, `CHIRO_NTFY_TOKEN` and `NTFY_PHONE_HASH` in `.env` (`.env.example` says how; this token stays there, as the ntfy container reads it too) | `CHIRO_NTFY_URL` ([ntfy](https://ntfy.sh), your own or the public one); a server with accounts needs a token, set in the setup's phone step |
| Known secrets | your names, IBANs, addresses are replaced before anything leaves | the master key (step 2), then entries in the web app | the same |
| Cloud classifier | a model reviews where new inbox files belong | a key for Claude, or another provider, on **AI providers**; then turn it on in **Clients** | the same |
| Mail | attachments, and the mails you choose, come into the inbox by themselves | an account on **Mail**: your provider's IMAP server, your login and an app password ([operations.md](operations.md#mail)) | the same |
| Chat | you ask a model about your archive in the web app | a provider on **AI providers** with its key (Anthropic's API is there already; a model on your own machines usually needs none); then add a chat in **Clients** | the same |

The PII service is built and measured for German documents: names, addresses, IBANs, German tax and
insurance numbers. Other languages are found less reliably. Your own names and numbers are caught
in any language by the known-secrets list.

A key or password in the environment can also come from a file: `CHIRO_SECRETS_KEY_FILE=/run/secrets/…`
instead of `CHIRO_SECRETS_KEY`, for Docker secrets. Without Compose, chiro reaches a service by its container
name when they share a Docker network (`docker network create chiro`, and add every container to it).

## 8. Your documents on other devices: mirrors

A mirror is a folder chiro keeps filled with your documents and their notes files up to a tier,
for a sync tool to carry to a laptop or a phone; files dropped into its `Inbox/` come into chiro's
inbox. Mirrors live in the data folder (`/data/mirrors/<name>`), are listed on the web app's
**Mirrors** page, and never change the vault. Point Syncthing (Send Only) or `rclone sync` at the
mirror's folder. [operations.md](operations.md#mirrors) shows both.

## 9. AI clients

In **Clients**, add a client: it gets a token once, and a tier limit (Open by default) that decides
which documents it sees. The Setup page's client step writes the configuration for Claude Desktop
and Claude Code. Clients read. One you allow to propose plans (on its card in **Clients**) can
suggest changes, which become a plan you review and apply; a client never applies one itself, and
sees only the tools it may use. One you let add to the inbox can drop a text or a file there,
which you file like any other.

A **chat** is a client that does not connect: a model at one of your AI providers that chiro asks
for you, on the web app's **Chat** page. Set the provider's key on **AI providers** (add the
provider there first if it is not Anthropic's API), then add a chat in **Clients**: a name, the provider and
a model. A new chat sees up to Ask (a document of that tier still waits for your approval) and
proposes plans you approve; its card in **Clients** changes both. You ask on the Chat page, from
the search (⌘K or Ctrl+K, then Tab), or with "Ask in chat" on a document or a folder, which
attaches it to your question.
[operations.md](operations.md#chats) says what it sees and what leaves the server.

## 10. Updating

Read the release notes first ([releases](https://github.com/verbindolai/chiro/releases)): a release
that changes the vault folder, `compose.yaml` or `.env.example` says so. The `release` tag moves
with each release; to decide yourself when to update, set `CHIRO_TAG` to a version such as `1.2`.

With Compose, download the release's `compose.yaml` again if it changed (your settings are in
`.env` and `compose.override.yaml`), then `docker compose pull && docker compose up -d`. With
`docker run`, pull the image, remove the container and run it again with the same command.
