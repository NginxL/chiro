# The vault format

A chiro vault is an ordinary folder. Everything that matters is in plain files you can open
without chiro: original documents, Markdown with YAML frontmatter, YAML and JSON Lines. What
chiro knows beyond that is a cache it rebuilds. Text is UTF-8 with LF line endings, and names
are Unicode NFC, so macOS, Linux and Windows agree on them. The machine-readable part is in
[vault-format/schemas/](vault-format/schemas/): JSON Schemas for notes files, folder notes,
`policies.yaml`, `mirrors.yaml` and `clients.yaml`.

## Layout

```
<vault>/
├── 00-09 System/
│   ├── 01 Chiro/                    chiro's own files; never shown to clients or mirrored
│   └── 02 Eingang/                  the inbox: documents waiting for review
├── 10-19 Finanzen/                  area
│   ├── 10-19 Finanzen.md            folder note (optional)
│   └── 12 Bank & Depot/             category
│       └── 12.02 Musterbank/        ID
│           ├── 2026-03-31 Musterbank - Kontoauszug März 2026.pdf
│           └── 2026-03-31 Musterbank - Kontoauszug März 2026.pdf.md    notes file
├── .chiro/                          cache, safe to delete
└── .trash/                          deleted documents until they are purged
```

Folders follow [Johnny.Decimal](https://johnnydecimal.com): areas (`10-19 Name`), categories
(`12 Name`) and IDs (`12.02 Name`), recognised by their numbers; the names after the numbers are
free and may be in any language (`02 Inbox` in an English vault). Documents live in ID folders;
plain subfolders inside an ID folder belong to it. Renaming the text after a number is always
safe. [starter-scheme.yaml](vault-format/starter-scheme.yaml) is the structure `chiro init`
creates, in German and English. Its questions (what the vault is for, a business's form and
staff, the country) choose which areas and categories a new vault gets, some of their names, and
the starter rules, such as how long business records are held; the answers are kept nowhere. Each
area keeps its number whatever else is chosen, so a business is always `30-39`.

Files chiro files are named `YYYY-MM-DD Correspondent - Title.ext`, at most 100 characters
before the extension, without the characters Windows or Obsidian links cannot take. A name you
give a file yourself is respected.

## Notes files

Every document has a notes file beside it, its file name plus `.md`: an ordinary Obsidian note
whose frontmatter holds the metadata and whose body embeds the document.

```markdown
---
chiro: 0
id: 01JDX4Q8M3K7R2B6YQ9T0C5W1E
file: "2026-03-31 Musterbank - Kontoauszug März 2026.pdf"
sha256: 9f2c4e0b1d7a6c3e8f5a2b9d0c4e7f1a3b6d9e2c5f8a1b4d7e0c3f6a9b2d5e8f
title: Kontoauszug März 2026
date: 2026-03-31
date_source: document
correspondent: Musterbank
type: bank-statement
tags: [finanzen/bank, steuer/2026]
added: 2026-04-02T09:14:00+02:00
source: scanner
---
![[2026-03-31 Musterbank - Kontoauszug März 2026.pdf]]

## Notes
Your own notes. chiro never edits this section.
```

- `id` is the document's identity for life: it survives renames and moves, and the `sha256`
  lets chiro find a document again after a move outside chiro.
- chiro owns the keys it defines and the `## Extracted text` section (OCR text of images, and
  the text of a mail kept as it came). You own `## Notes`, every other section and every other
  key; chiro keeps unknown keys and their order.
- What chiro writes there of a scan, a file's name or a mail is a stranger's words, and a note
  program acts on what a note holds. So the text under `## Extracted text` is written so that no
  part of it is Markdown: a backslash stands before what would start a link, a picture, a tag, a
  heading, code, a formula or a comment (`\[`, `\<`, `\#`), and the program shows the characters
  without fetching or running anything. And no value chiro sets in the head of a notes file
  beside a file holds `<%`, whether chiro made it (a title made of the file's name, a sender
  read from a letterhead, the `suggested_*` keys, `imported_from`), a client proposed it or you
  typed it: chiro writes a blank between the two characters, so that a template plugin finds no
  command there. A file that comes in through chiro (an upload, a client, a mail) gets such a
  name too. `file` names the file as it is on disk, so a file you put into the vault yourself
  keeps the name you gave it, there and in the embed. A Markdown document's own head and text
  are its author's, and are written as given, except what an AI client writes: a document it
  added to the inbox, and a note it creates or edits with a plan (you approve the text, but the
  plan does not show what a plugin would do with it). A client can be talked into writing
  anything by what it reads. Its head holds no `<%` either, and no key that is not a plain word (letters,
  digits, blanks, `_`, `-`, `.`). Its text, a new note's heading included, keeps headings, bold,
  italics, strikethrough, lists, task boxes, quotes, tables, rules, and links to a web page or a
  mail address (`[text](https://…)`, `[text](mailto:…)`); everything else that starts markup gets
  a backslash, as in `## Extracted text`: code of every kind (so no plugin finds a block or a query
  to run), HTML, pictures and other embeds, links into the vault, tags, formulas, comments and
  fields. A backslash the text already has before a sign stays the escape it is, so a text written
  this way reads the same when it is written again. A client's edit sends a note's whole new text,
  or the whole `## Notes` of a document, and all of it is written this way: your own links, tags
  and code in that note show as characters after a client edits it. A Markdown document's title is
  its own `title`, else its first `# Heading` as it reads, without Markdown's backslashes. Text an
  older chiro wrote stays as it was written.
- A Markdown document carries the same frontmatter itself, instead of a notes file beside it.
- In the inbox, `suggested_*` keys hold chiro's suggestion of where the document belongs.
  `suggested_by` names the cloud classifier when it chose the folder. What the classifier
  answered beside the folder is in `suggested_classifier_type`, `_title`, `_correspondent` and
  `_tags` (the tags it added), whether chiro took it or not; where it took the rules' place, the
  rules' value is in `suggested_rules_type`, `_title` or `_correspondent`. Filing clears them all.
- `source` says how a document came in: `upload`, `import`, `scanner`, `cli`, `external` (put
  into the vault outside chiro), `mirror:<name>` from a mirror's inbox, `mail:<id>` from a mail
  account, or `client:<id>` from an AI client, for a document it added to the inbox or a note it
  proposed.
- A document from a mail account also has `mail_from`, the one address the mail said it was from,
  and `mail_subject`, its subject. Both are what the mail claimed, not what chiro verified, and
  they are for your review: no AI client is shown them. Like the other values chiro makes when
  a file comes in, neither holds `<%`.
- A mail account's folder can be set to keep the mail itself beside its attachments. The mail is
  then a document of its own, titled by its subject and dated by the day it was sent, in one of
  two forms. As it came: the file is the mail (`.eml`), and `## Extracted text` holds who it was
  from and to, when, its subject and the text a reader of it sees, written so that no word of it
  is Markdown (`\[`, `\<`, `\#`): nothing in it is a link, a picture, a tag or code to the
  program that shows the note. Or printed: the file is a PDF of that text, with the mail attached
  to it. Either way the text is what the mail shows its reader: what its HTML hides, and pictures
  and other content it would load from the web, are only in the original.
- `flags` (`hidden_text`, `javascript`, `injection_suspect`) are set by chiro's checks of what a
  PDF hides from a reader, and of a mail's text, also the text it hides; only you take one out.

## Folder notes and tiers

Any area, category or ID folder may have a folder note named after it (`10-19 Finanzen.md`). Its
frontmatter sets what everything below inherits: `tier`, `trash_retention_days`, `hold`,
`backup: exclude`, `ocr: off`, `search: metadata` (found by metadata only, not by its text) and
`injection: patterns`. Its body is yours.

A tier says what a document releases to a local and to a cloud client: the full text, redacted
text, either only after your approval, or nothing. The default tiers, from most open, are `open`,
`redacted`, `ask` and `sealed`; `policies.yaml` defines them and can rename or add tiers. A
document's tier is the most restrictive of its folders' tiers, the rules in `policies.yaml` that
match it, and its own `tier`; a setting below can tighten a tier, never loosen it. The last tier
never leaves the server.

## chiro's own files

```
00-09 System/01 Chiro/
├── policies.yaml          tiers, rules, trash and limits
├── mirrors.yaml           sync targets and their limits
├── clients.yaml           AI clients and chats, their trust and limits (tokens only as SHA-256)
├── backup.ignore          what backups leave out, in gitignore syntax
├── journal/2026-11.jsonl  every change to the vault, in order
├── undo/2026-11.jsonl     applied plans and how to reverse them
└── audit/2026-11.jsonl    every client request and every decision
```

The logs are JSON Lines, append-only, one file per month. This folder holds what the archive
needs to be the same archive on another server. Secrets are never in the vault: the known-secrets
list, its key and backup passwords live in chiro's data folder or the server's environment
([configuration.md](configuration.md#what-chiro-keeps-for-itself)), and client tokens are kept only
as their SHA-256.

`.chiro/` is a cache (the search index, embeddings, extracted text, fingerprints): delete it and
chiro builds it again. Deleting never removes a file: a document and its notes file move to
`.trash/<date>_<id>/` with where they came from, and are purged after the retention days.

`chiro doctor` checks a vault against this format and the schemas, and says what to fix.

## A vault, an empty folder, or neither

chiro asks this of every folder it is pointed at: the server's `CHIRO_VAULT`, and the `VAULT` of
each command.

- **A vault** has `00-09 <name>/01 <name>/policies.yaml`, whatever the text after the numbers.
  Nothing else marks it: a vault without `.chiro/` is still a vault, and chiro builds the cache
  again.
- **An empty folder** is missing, empty, or holds nothing but `.chiro/`, `lost+found` (a new file
  system has one at its root; chiro leaves it out of the vault) and the files an operating system
  writes into folders by itself: `.DS_Store`, `._*`, `.localized`, `Thumbs.db`, `desktop.ini`. A
  new vault may be made in it, by `chiro init`, `chiro import` or the first setup in the browser.
- **Any other folder is no vault, and chiro writes nothing into it**: no `.chiro/`, no notes
  files, no folder notes, no index. The server starts but serves no vault, and says why in its log
  and on the web app's first page. Every command refuses it with exit code 2, except `chiro
  doctor`, which only reads and can check a folder before you import it. Its files come into a
  vault through `chiro import` or the setup's import, which only read the folder they import from.

A vault that stops being one while chiro runs (its `policies.yaml` deleted, or files put into an
empty folder before the setup made a vault there) is refused the same way from its next sync on.
