# <picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/wordmark-dark.png"><img alt="chiro" src="docs/images/wordmark-light.png" width="97" height="38"></picture>

[![CI](https://github.com/verbindolai/chiro/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/verbindolai/chiro/actions/workflows/ci.yml?query=branch%3Amain)
[![Latest release](https://img.shields.io/github/v/release/verbindolai/chiro?label=release)](https://github.com/verbindolai/chiro/releases/latest)
[![Licence: AGPL-3.0-only](https://img.shields.io/badge/licence-AGPL--3.0--only-blue)](LICENSE)
[![Image on ghcr.io](https://img.shields.io/badge/image-ghcr.io%2Fverbindolai%2Fchiro-2496ED?logo=docker&logoColor=white)](https://github.com/verbindolai/chiro/pkgs/container/chiro)

A self-hosted document archive whose source of truth is a plain folder: your letters, bills,
contracts and statements as PDFs, images and Markdown, in [Johnny.Decimal](https://johnnydecimal.com)
folders, each document with a small Markdown notes file beside it. chiro puts a web app, search,
OCR, backups and an AI gateway on top of that folder, and every client, AI or synced device, passes
one gate that limits what it sees and turns every change it wants into a plan you approve.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/vault-dark.png">
  <img alt="The vault view of chiro's web app in tiles: the areas of the fictional sample vault in colour, its documents by tier, and the latest documents with their first pages" src="docs/images/vault-light.png">
</picture>

## What it does

- **Plain files, no lock-in.** The vault is an ordinary folder you can open in Finder, back up with
  anything, or read as an [Obsidian](https://obsidian.md) vault. chiro's cache is disposable; the
  [vault format](docs/vault-format.md) is documented, with JSON Schemas.
- **An inbox that files.** Scans, uploads, phone photos, files dropped into a synced folder and the
  attachments of your mail land in the inbox, get OCR'd (German and English), and come with a
  suggestion of where they belong, learned from what you filed before. Optionally a model reviews the suggestions, on redacted
  text: Claude, or one at a provider you choose.
- **Search** by words and, with [Ollama](https://ollama.com), by meaning.
- **A web app** for one owner, signed in with passkeys, installable on a phone. On Android it is in
  the share menu, so a scanner app's PDF goes from there into the inbox.
- **An AI gateway (MCP)** for Claude Desktop, Claude Code or a local agent. Each client has a tier
  limit: it sees Open documents in full, Redacted ones with names, IBANs and addresses replaced,
  Ask ones only after you approve on your phone, and Sealed ones never. Clients only read; what
  they want to change becomes a plan. One you allow can drop a text or a file into the inbox for
  you to file.
- **A chat in the web app.** Ask a model about your archive: Claude at Anthropic's API, any
  OpenAI-compatible provider, or a model on your own machines. It is a client like the others: it
  searches and reads through the same gate, within its tier limit, and what it asks to read or
  wants to change you decide right in the conversation.
- **Plans for every change.** Filing, renaming, OCR, a client's or a device's edits: each change is
  a plan you review, applied all or nothing, journalled and undoable.
- **Backups and mirrors.** Nightly [restic](https://restic.net) backups to a disk, a server or a
  cloud through rclone, with regular test restores; mirrors carry your documents to other devices
  through Syncthing or rclone, and bring back what you drop into their inbox.
- **Prompt-injection defences.** Text a reader cannot see on the page is left out of what any model
  reads, and documents that look like instructions to a model are flagged and wait for you.

## Screenshots

All from the fictional sample vault.

<table>
  <tr>
    <td width="50%" valign="top">
      <img alt="The inbox: a scanned invoice, OCR'd, with chiro's suggestion of folder, title, date and correspondent" src="docs/images/inbox.png"><br>
      <b>Inbox.</b> A scan, OCR'd, with a suggestion of where it belongs.
    </td>
    <td width="50%" valign="top">
      <img alt="A document's What a client sees tab: the text a cloud AI client gets, with the address, name, licence plate and IBAN replaced by placeholders" src="docs/images/client-view.png"><br>
      <b>What a client sees.</b> A Redacted document as a cloud AI client gets it.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img alt="Two plans from an AI client waiting for review: new titles and tags for four documents, and a new note" src="docs/images/plans.png"><br>
      <b>Plans.</b> An AI client's changes wait for you to apply or reject them.
    </td>
    <td width="50%" valign="top">
      <img alt="The approval page on a phone: a client asks for a payslip, the page shows the exact redacted text it would get, then Allowed once" src="docs/images/approval-phone.png"><br>
      <b>Approval on the phone.</b> An Ask document leaves only once you allow it.
    </td>
  </tr>
</table>

## Security model

chiro runs on your server and keeps your documents there. Nothing leaves it unless you set a
client up for it. The gate sits between the vault and everything else: every request names a
client and its token, is checked against that client's tier limit and the folder's tier, and is
written to an audit log in the vault. Cloud AI clients never see more than their tier allows, and
Redacted text is checked by two detectors (your own list of known secrets, and Presidio with
GLiNER in a separate service) before it goes out. The models chiro calls itself, the classifier
and a chat, are clients behind the same gate. Their keys, like every password chiro uses, are
write-only: set in the web app, kept encrypted under one master key that lives only in the
server's environment, and never shown again. Changes from clients and devices never apply themselves. The web app has no
passwords, only passkeys, and the setup link that makes the first one works once. To report a
vulnerability, see [SECURITY.md](SECURITY.md).

## Quick start

chiro needs Docker, about 2 GB of memory, and an https address with a name for passkeys
([Tailscale](https://tailscale.com)'s `tailscale serve` is the easiest way). In a folder of its own:

```bash
curl -fsSLO https://raw.githubusercontent.com/verbindolai/chiro/main/docker/compose.yaml
curl -fsSL -o .env https://raw.githubusercontent.com/verbindolai/chiro/main/docker/.env.example
mkdir -p vault data     # chiro runs as 1000:1000; CHIRO_UID and CHIRO_GID in .env change that
# set CHIRO_PUBLIC_URL in .env to your https address
docker compose up -d
docker compose exec -T chiro chiro keygen >> .env   # the master key; keep a copy offline
docker compose up -d
docker compose logs chiro | grep -A5 Setup:
```

Open the setup link at your https address: it makes your passkey and the vault, empty from a
starter structure in German or English, or from a folder you already have. Search by meaning,
redaction for cloud clients and pushes to your phone are companions you switch on in `.env`.

## Documentation

- [Installing chiro](docs/install.md): Docker Compose, https, the first setup, backups, the
  optional services.
- [Running chiro](docs/operations.md): passkeys, AI clients, AI providers and chats, approvals,
  OCR, restores, mirrors.
- [Configuration](docs/configuration.md): every setting and where chiro keeps its files.
- [The chiro command](docs/cli.md): the admin CLI, OCR, hidden text, importing an existing folder.
- [The vault format](docs/vault-format.md): folders, notes files, tiers, and the
  [JSON Schemas](docs/vault-format/schemas/).

## Status

chiro is at v1.x and runs one real archive every day, its author's, of a few hundred documents. It is
built for one owner per instance, on an amd64 or arm64 server. It was built for a German household's papers:
the sample vault, the PII service and the OCR default are German; the web app is in English, and the
starter folders come in German or English. Expect rough edges, and read the release notes before you
update: a release that changes anything about the vault folder says so.

## Develop

Needs JDK 25, Node 26 and pnpm (version pinned in `web/package.json`).

```bash
./gradlew ktlintFormat build         # format, compile and test everything Kotlin
cp -R sample-vault my-vault          # a copy of the fictional sample vault to work on
CHIRO_VAULT=$PWD/my-vault ./gradlew :server:run      # server on http://localhost:8080
cd web && pnpm install && pnpm dev   # web app on http://localhost:5173, proxies to :8080
```

Sign the browser in with a passkey: `./gradlew :cli:installDist`, then
`cli/build/install/chiro/bin/chiro passkeys enroll my-vault --name Dev`, and open the link it prints
on port 5173.

`pnpm build` writes `web/dist`, which the next Gradle build bundles into the server.

```
core/      Kotlin: vault model and logic shared by server and CLI
server/    Kotlin/Ktor: API, web app host, the MCP gateway (/mcp)
cli/       Kotlin: admin CLI that runs on the server
web/       React + TypeScript (Vite), bundled into the server image
pii/       Python: the PII service (Presidio, GLiNER) and the injection classifier
docker/    the reference compose file and its .env.example
docs/      install, operations, configuration, the CLI, the vault format
sample-vault/            fictional vault for tests and demos (generated, don't edit)
tools/sample-vault-gen/  the generator for sample-vault/
evals/     question sets with known answers, and a prompt-injection corpus
```

Every document, name, IBAN and address in this repository is invented. Please keep it that way:
see [CONTRIBUTING.md](CONTRIBUTING.md).

## Licence

Copyright © 2026 verbindolai. chiro is free software under the [GNU Affero General Public License v3.0 only](LICENSE)
(AGPL-3.0-only): you may use, change and share it, and if you run a changed version as a service for
others, you must offer them its source. Contributions are accepted under a contributor licence
agreement, see [CONTRIBUTING.md](CONTRIBUTING.md). Third-party components and their licences are
listed in [NOTICE.md](NOTICE.md).

Johnny.Decimal is a trademark of Coruscade Pty Ltd. chiro is an independent project that works with
the [Johnny.Decimal](https://johnnydecimal.com) system. It is not affiliated with Johnny.Decimal or
endorsed by it.
