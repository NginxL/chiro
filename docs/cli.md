# The chiro command

The `chiro` command runs on the server, next to the vault (in the container:
`docker exec chiro chiro …`; locally: `./gradlew :cli:installDist`, then
`cli/build/install/chiro/bin/chiro`). It sets up and maintains a vault; daily work happens in the
web app. A new instance needs none of it: the setup link in its log makes the owner's
passkey and the vault in the browser.

```bash
chiro init /path/to/new-vault --lang de     # empty vault from the starter structure
chiro init /path/to/new-vault --use private,business --form vat --country at --dry-run   # its folders for these answers
chiro doctor sample-vault                    # check against the vault format; exit 1 on problems
chiro tiers sample-vault --tier ask --why    # effective tiers and where they come from
chiro reindex sample-vault                   # rebuild the search index in .chiro/ (a cache)
chiro search sample-vault Nachzahlung Nebenkosten
chiro inbox my-vault --intake                # the inbox with chiro's suggestions
chiro file my-vault <id>                     # propose filing an inbox document; --apply applies it
chiro inbox my-vault --accept                # one plan filing every suggestion that names a folder
chiro plans my-vault                         # plans waiting for review
chiro apply my-vault <plan>                  # apply one; chiro reject drops it, chiro undo reverses it
chiro apply my-vault --all                   # every pending plan you proposed, oldest first
chiro ocr my-vault                           # OCR for scans and images: one plan per document
chiro clients add my-vault --name "Claude Desktop (Laptop)"   # an AI client; prints its token once
chiro clients list my-vault                  # clients, their trust and tier limits
chiro clients limit my-vault <id> <tier>     # change a limit; raising one needs --yes
chiro clients revoke my-vault <id>           # its token stops working
chiro flags my-vault                         # flags for PDFs with hidden text or JavaScript: one plan
chiro trash my-vault                         # the trash with purge days; --purge, --empty --yes
chiro known-secrets list                     # your own names and numbers, redacted first (was: chiro secrets)
```

`chiro --help` lists every command in a line, `chiro <command> --help` explains it, and
`chiro --debug <command>` shows chiro's log lines and, when something fails, the whole stack
trace. The exit code is 0 when the command did its work, 1 when the check found problems or the
change was refused or failed, and 2 for wrong usage (an unknown option, a missing argument, an
id that matches nothing). A new vault's folder names follow the system's language: German on a
German system, English everywhere else; `--lang` picks one.

`chiro init` asks nothing, but takes the answers the setup page asks for as options: `--use` says
what the vault is for (`private`, `employee`, `kids`, `study`, `business`, comma-separated; default
`private,employee`), `--form` what kind of business (`small` without VAT, `vat`, `company`), `--staff`
that it has employees, and `--country` (`de`, `at`, `ch`, `other`; default `de`) names a few folders
and sets how long business records are kept. `--dry-run` lists the folders and rules they give and
creates nothing. chiro keeps the answers nowhere.

Every command that takes a `VAULT` refuses a folder that holds files but no vault (exit 2), except
`chiro doctor`, which checks it and writes nothing. `chiro init` makes a vault in an empty folder;
`chiro import SOURCE VAULT` brings a folder's files into one and only reads them.

`doctor`, `tiers` and `search` only read, and `reindex` writes only `.chiro/`. The other
commands keep the change journal in `00-09 System/01 Chiro/journal/` and change files only
through plans: `file`, `inbox --accept`, `undo`, `import`, `ocr` and `flags` propose them for you to apply, while
`inbox --intake` applies its own, which adds notes files to new inbox files, and so does the
server's OCR of new inbox files. Every command that syncs, and the server's watcher, also
repairs what an outside change left out of step, as `chiro` (a notes file left behind by a move, a copied pair, a new file in an ID folder, an outside edit); `doctor` lists those repairs
before they happen. Try them on a copy
of the sample vault (`cp -R sample-vault my-vault`), since `sample-vault/` is generated.

Each plan applies all or nothing. `apply --all` goes on past one that fails, which stays
pending, and exits with 1 at the end; plans from clients or mirrors wait to be applied one by
one, after you have looked at them. `reject --all` drops every pending plan, also those of
clients, mirrors and chiro, so it lists them first and rejects only with `--yes`. `undo` proposes
the plan that reverses an applied one; `undo --apply` applies it at once.

Search is full text by default. With `CHIRO_OLLAMA_URL` set (the server's Ollama, see
[operations.md](operations.md)), the server also embeds every document, and `search`
merges full text and vectors;
`CHIRO_EMBED_MODEL` picks the model (default `embeddinggemma`). Embedding never holds up an
import or any other change: full text is there at once, and the server adds the vectors in the
background (`/api/status` → `semanticSearch`). `chiro reindex` embeds there and then instead.

**`search: metadata`.** A folder note with `search: metadata` keeps the text of everything below
it out of search: those documents are found by title, correspondent, type, folders and tags
only, their text neither indexed nor embedded. Use
it for books and other long texts, whose words only add noise and take long to embed. The next
rebuild of the index drops their text; the inbox is never affected.

The search eval (`evals/search-questions.yaml`) runs with the tests and prints its score: 35 of
37 with full text alone (MRR 0.84), on the sample vault as it comes, whose scans have no text
layer. After OCR all 37 pass; that test runs when OCRmyPDF
and Tesseract are installed (below). To measure embedding models against a real Ollama:

```bash
ssh -N -L 127.0.0.1:11435:127.0.0.1:11434 <server> &
CHIRO_OLLAMA_URL=http://127.0.0.1:11435 ./gradlew :core:test --tests '*SemanticSearchEvalTest*'
```

## OCR

Scans without a text layer and images get their text by OCR, with OCRmyPDF and Tesseract in
German and English.
A scan's OCR'd PDF/A replaces it, with `ocr: true`, and the
scan goes to the trash, where it waits like any trashed file; undo swaps them back. An image
keeps its file, and its text goes into its notes file under `## Extracted text`, where search
and Obsidian find it. PDFs with text or a digital signature are never touched.

- **Inbox:** the server OCRs new inbox files in the background, one at a time, after intake
  has given them a notes file and a first suggestion; the suggestion is then made again from
  the text.
- **Import:** `chiro import` OCRs while it makes its plans, so the suggestions read the text,
  and the plans put the OCR in place. `--no-ocr` skips that; `--dry-run` lists the ten
  longest files to OCR with their pages, and the totals.
- **Filed documents:** `chiro ocr my-vault` proposes one plan per document for review
  (`--dry-run` lists what needs OCR with its pages, longest first, `--inbox` only the inbox,
  `--apply` applies each plan at once).

**Damaged scans.** Some scanner apps and copiers write JPEGs that end too early; PDF viewers
show them, but OCRmyPDF fails on them after it has read the text. chiro then keeps the scan as
it is, byte for byte, and puts the text into the notes file under `## Extracted text`, as for
an image; the log says "kept the original; text in the notes file". An OCR'd PDF that OCRmyPDF
calls invalid never replaces a scan.

**`ocr: off`.** A folder note with `ocr: off` (or `ocr: false`, as Obsidian's checkbox writes
it) turns OCR off for that folder and everything below it, on every path: the import,
`chiro ocr` and the server. Use it for books and other long scans nobody needs to search; a
dry run lists what it leaves out. The inbox is never off. For an import that creates the vault,
put it under `folders:` in the mapping (below), or in the old folder's own folder notes, which
the new vault takes it from.

The chiro image has the tools. Elsewhere, install them yourself (`brew install ocrmypdf
tesseract-lang` on a Mac, `apt install ocrmypdf tesseract-ocr-deu` on Debian and Ubuntu);
without them, chiro says so and goes on without OCR. `CHIRO_OCR=off` turns it off everywhere
(the inbox, imports, the OCR page and `chiro ocr`),
`CHIRO_OCR_LANGUAGES` sets the languages (default `deu+eng`), `CHIRO_OCR_JOBS` how many pages
run at a time (default 1, which leaves the server's other core free).

## Hidden text

A PDF can hold text nobody sees on its pages, put there to steer an AI model that reads it:
white on white, a point high, beside the page, drawn invisible. chiro checks every PDF that
comes in, at intake, on import and after OCR, glyph by glyph against what the page shows:

- What a reader cannot see is left out of the text chiro extracts, so search, the suggestions,
  the cloud classifier and AI clients (`get_document` too) never read it. The file itself is
  never changed.
- The notes file gets `flags`: `hidden_text`, `javascript`, and `injection_suspect` when hidden
  text or the PDF's metadata reads like instructions to a model. `injection_suspect` makes the
  document at least `ask`, and any flag makes AI clients wait for your approval.
- The OCR layer of a scan is invisible by design and counts as the page's text, chiro's own
  OCR included.
- PDFs that came in before the check: `chiro doctor` lists them as notices, and
  `chiro flags my-vault` proposes one plan that adds their flags (`--dry-run` lists them).
  The web app's Doctor page does both: it checks once a day by itself, and "Propose the flags
  as a plan" makes the same plan. Flags are only ever added; you take one out yourself.

## Moving an existing Johnny.Decimal folder in

`import` into a missing or empty folder creates the vault first, then proposes the files as
plans:

```bash
chiro import /path/to/old /path/to/vault --map map.yaml --dry-run   # where each file would go; creates nothing
chiro import /path/to/old /path/to/vault --map map.yaml             # the vault, and one plan per category
chiro plans /path/to/vault                                           # review them
chiro apply /path/to/vault --all                                     # then apply them all
```

The new vault's structure comes from the old folder's Johnny.Decimal tree: the areas,
categories and IDs that are valid (`10-19 Name`, `11 Name`, `11.01 Name`, with matching
numbers), with area folders written as `10-19 Name`. A folder with no Johnny.Decimal tree, such
as a pile of scans, gets the starter structure instead, and every file goes to the inbox with a
suggestion. `--structure source` or `--structure starter` decides it yourself, for example to
move a Johnny.Decimal folder into the starter structure with a mapping; `--lang` names the
folders in German or English. Either way the System area and the tier rules come from the
starter structure, and your
folders start at the default tier (Redacted) until you set `tier:` in their folder notes. A
folder note in the old folder that says `ocr: off` or `search: metadata` passes that on (see
OCR and search above).

Into an existing vault, `import` only proposes plans. A target that is neither empty nor a
vault is refused, and so is a source inside the vault or the other way round. To build the
structure first and change it before any file arrives, run
`chiro init /path/to/vault --from /path/to/old`, edit the folders, then `import`.

`import` copies; the old folder is only read. For each file:

1. Empty notes, Obsidian canvases (`.canvas`), code and app files, and folders under `skip:`
   are left out.
2. A file in a folder under `map:` goes to that vault ID folder. The longest match wins; the
   plan creates the ID if it is new, but its category must exist.
3. Otherwise it goes to the vault ID with the same number as an ID in its path
   (`…/21.01 Anything/…` goes to the vault's `21.01`), whatever the names.
4. Otherwise it goes to the inbox, with a suggestion like any new arrival.

The suggestions learn from the files that rules 2 and 3 place: their text and old names
teach chiro what each ID holds, even in a vault that `import` has just created. A file lying
in a category without an ID (`…/61 Versicherungen/scan.pdf`) is suggested within that
category; files in a folder without an ID number below it (`…/61 Versicherungen/Lindwurm/…`)
all go to one ID of that name, existing or new. `--dry-run` says how many inbox files get a
folder and in which categories; `--suggestions` lists each one. To see how good the
suggestions are before you import, `--eval` holds out each file whose folder is known, as if
it came in without a place, and counts how often chiro would put it back (reads only):

```bash
chiro import /path/to/old /path/to/vault --eval
```

Optionally a model reviews these suggestions (Claude Haiku at Anthropic's API, unless its entry
in Clients names another provider and model), on the classifier view only:
the folder tree without what is sealed, example file names, and per file its name
and about 300 characters of redacted text; a file the rules place in a sealed folder never
goes out. It is off until you set `active: true` in its entry in `clients.yaml` and give the
server its provider's key, on the web app's AI providers page or as `ANTHROPIC_API_KEY` for
Anthropic ([operations.md](operations.md)).
`--no-cloud` keeps one run local; `--eval` then also shows what the classifier adds.

Each file gets the canonical name (`YYYY-MM-DD Correspondent - Title.pdf`), from the date and
title in its old name, else from its text, which for a scan or a photo is its OCR (see OCR
above); a file with no date anywhere gets its modification date. Its notes file records the old path as `imported_from`. Without `--map`, only rules 1,
3 and 4 apply. The mapping is YAML, with paths relative to the old folder. Paths are compared
in Unicode NFC, so a folder copied from a Mac with decomposed umlauts still meets the mapping on
Linux, and the vault's folders and `imported_from` get NFC names:

```yaml
map:    # old folders without an ID, or with the wrong number, to vault ID folders
  "Finanzen/Kranich": "10-19 Finanzen/11 Bank & Depot/11.02 Kranich Invest"
  "10 Finanzen/12 Belege/13.01 Baumarkt": "10-19 Finanzen/12 Rechnungen & Belege/12.03 Baumarkt"
skip:   # old folders that are not paperwork
  - "Studium/Skripte"
folders:  # settings for the vault folders these old folders become, if import creates the vault
  "40 Health": {tier: sealed}
  "70 Education/75 Books": {ocr: off, search: metadata}
```

`folders` sets `tier`, `ocr: off` and `search: metadata` in the folder notes of a
vault that `import` creates, before it plans or OCRs anything, so the first import already
keeps a sealed area sealed and leaves the books unread and out of search. An old folder there becomes the vault folder its files go
to: a folder under `map` its target, an area, category or ID folder the one with its number.
A folder that becomes none of its own (one whose files go to the inbox, or one inside a mapped
folder), an old folder that does not exist, an unknown key or an unknown tier stops the import
before it creates anything. Into an existing vault, `import` changes no folder note: it checks
that the folder notes say so already and otherwise stops with what to set where. A dry run
points at old folders with PDFs of 100 pages or more that still need OCR, and says how to leave
them out.

A Markdown note comes in as a Markdown document: chiro writes its frontmatter into the copy
instead of a notes file beside it, and keeps the note's own keys, except those chiro keeps
itself.
Its title is its first `# heading` unless its frontmatter has one. Notes with `[[links]]` are
flagged in the plan, since imported files get new names.
