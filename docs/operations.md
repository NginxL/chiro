# Running chiro

What you do with a running chiro, after [install.md](install.md): passkeys, mail, AI clients,
approvals on your phone, the optional services, OCR, backups, restores and mirrors. Every setting is in
[configuration.md](configuration.md).

The `chiro` command runs inside the container, next to the vault (`/vault`). The examples use
Compose, run in the folder of `compose.yaml`; with `docker run`, write `docker exec -it chiro` for
`docker compose exec chiro` and `docker logs chiro` for `docker compose logs chiro`.

```bash
docker compose exec chiro chiro doctor /vault
```

`<server>` is your server's name or address, and `https://<server>:8443` stands for chiro's https
address (`CHIRO_PUBLIC_URL`).

## Memory

A server without swap can stall as a whole when a process runs out of memory, so chiro and each
companion have a hard cap: `CHIRO_MEMORY` for chiro (`2g` by default), and `mem_limit` in
`docker/compose.yaml` for the companions (Ollama `2g`, the PII service 3500 MB, ntfy 128 MB).
chiro's JVM takes half of its cap as heap (`CHIRO_SERVER_OPTS`); OCR and `chiro …` commands in the
container share the rest. A one-off `docker run` of the image (an import, a doctor check, an eval)
gets its own cap too: add `-m 1500m` to it.

## Passkeys and the web app

The web app is at chiro's https address: search, browsing, the viewer and what a client sees of a
document, the inbox, plans, approvals, and the owner's settings.
It has one owner, who signs in with a passkey;
there are no passwords. A new instance makes the first passkey with its setup link
([install.md](install.md#5-first-setup-in-the-browser)). For a vault made in the shell, make a link
in the container and open it, within ten minutes, in the browser that should hold the passkey:

```bash
docker compose exec chiro chiro passkeys enroll /vault --name "Laptop"
```

From then on, the app's Passkeys page adds passkeys on further devices, lists them and the
signed-in sessions, and removes them; a session lasts at most 14 days, and ends after 3 days without
use. To recover (a lost phone, no passkey left):

```bash
docker compose exec chiro chiro passkeys list /vault
docker compose exec chiro chiro passkeys remove /vault <id>   # and signs its sessions out
docker compose exec chiro chiro passkeys sign-out /vault      # every browser
```

Several instances on one server name each keep their own passkeys: a browser offers only the ones
of the instance it is on.

On a phone, open the https address and add it to the home screen: the app installs as a PWA. Its
Inbox takes a photo of a letter or files from the phone, and chiro suggests where they go.

### Sharing to chiro from another app

On Android, chiro installed from Chrome (in Chrome's menu, **Install app**, or **Add to Home screen**
and then **Install**; a mere shortcut does not count) appears in the system's share menu. Share one or more PDFs or images to it from any app: a scanner app such as
Genius Scan or Adobe Scan, the Files app, a mail's attachment. chiro opens on **Shared with chiro**,
which lists them; **Add to the inbox** uploads them as the Inbox's **Add files** does, with the same
checks, and the page then shows chiro's suggestion for each, with a link to it in the inbox.
**Discard all** or a file's **×** drops them instead.

- Shared files wait in this browser, not on the server, until you add or discard them. Any web page
  could send files to chiro's share address, so nothing goes into the inbox without your tap. The
  Inbox page says when shared files wait.
- A browser that is not signed in keeps them through the passkey sign-in, and the page lists them
  after it. The upload is the signed-in owner's own; there is no other way in.
- What receives a share is a service worker, which does only that: it caches nothing, neither pages
  nor documents nor answers of the server. At most 50 files of up to 200 MB each wait at once.
- A share that came before the service worker was there (the first start, or after the browser's
  data for chiro was cleared) is not kept, and the page says so: share the files again.
- A file chiro already has is refused, as with every upload. A name without an extension chiro
  takes (a scanner app may share "Scan 14 Mar") gets the one of its type.
- A chiro installed before it had this appears in the share menu once Chrome has updated the
  installed app, which it does on its own some time after you open it; removing chiro from the home
  screen and installing it again is quicker.

Safari on iPhone and iPad has no share target for web apps, and chiro does not appear in their share
menu. There, use **Add files** or **Photo** on the Inbox page: the picker offers the photo library,
the camera and the Files app, where scanner apps can save their PDFs.

### Importing a folder from a laptop

The web app's Import page takes a folder dragged into the browser. From a laptop's command line,
with the chiro CLI built from this
repository (`./gradlew :cli:installDist`, then `cli/build/install/chiro/bin/chiro`):

```bash
chiro import ~/Documents/Archive --server https://<server>:8443 --dry-run
chiro import ~/Documents/Archive --server https://<server>:8443 --map mapping.yaml
```

It prints a code; type it into the web app (Import, or `/connect`) to give that one run an import
key for 12 hours, which opens imports and nothing else. The folder is only read: its files are
hashed, uploaded in pieces (a run that broke off resumes where it stopped) and wait in chiro's data
folder until the plans the import proposes are applied, rejected or expired. Review and apply them
in the web app's Plans. The mapping file is described in [cli.md](cli.md#moving-an-existing-johnnydecimal-folder-in).

## Mail

chiro can read your mailboxes and take what they bring into the inbox: every attachment it reads
(PDFs, pictures, text files) and, for the folders you say so, the mail itself. Nothing a mail
brings is filed by itself: each document waits in the inbox like an upload, with the same checks.

### Adding an account

On the web app's **Mail** page, add an account: a name, the mail server (its IMAP address, such as
`imap.example.org`), the login name, and TLS (port 993) or STARTTLS (port 143). chiro never signs
in over a connection without encryption, and checks the server's certificate.

Then set the account's password on its card. It is kept like every key and password
([Keys and passwords](#keys-and-passwords)): encrypted with the master key and never shown
again. In the environment its name is `CHIRO_MAIL_<ID>_PASSWORD`, the account's id in capitals
with `_` for `-`.

A password set on the card belongs to the server and the login it was set for. Change either, and
chiro clears the password before it saves the change: set it again for the new login. If it
cannot clear it, the account stays as it was. A password in the environment is not chiro's to
clear: it goes to whatever server the account names.

Use an **app password** where your provider offers one: a password made for this one program,
which you can take back without changing your own. Many providers want IMAP turned on first, in
the mailbox's settings. Signing in through the provider's website (OAuth) is not supported, so an
account that allows nothing else, as most Microsoft 365 accounts do, cannot be read.

**Test the connection** signs in and lists the account's folders. It takes and marks no mail, is
over within two minutes, and runs six times a minute at most.
chiro looks at every account every 5 minutes; the Mail page changes that, and **Check now** looks
at once. An account can be turned off without removing it. Removing an account leaves the
documents it brought.

### Folders and their rules

An account reads `INBOX` unless you say otherwise, and up to 20 folders. Each folder has a rule:

- **What chiro takes from a mail:** the attachments; or the attachments and the mail itself, as
  it came (the file is the mail, an `.eml`, and its notes file holds the text a reader sees) or
  as a PDF (that text printed, with the mail attached to the PDF).
- **What happens to a finished mail:** nothing, it is marked read, or it moves to a folder you
  name, which chiro makes if the account has none of that name. chiro never deletes a mail.
- **The mail already in the folder** is left alone unless you tick "Also the mail already in
  it": a new rule starts with the next mail that arrives.

A folder you move mail into, or one a rule at your provider fills, keeps the rest of your mail
out of chiro's sight: it opens only the folders you name.

### What comes in, and what stays

- Each attachment becomes a document in the inbox, with `source: mail:<id>` and, for your review,
  the address and the subject the mail gave. They are the mail's own words, not something chiro
  verified, and no AI client is shown them. The mail itself, where a rule keeps it, is titled by
  its subject and dated by the day it was sent.
- Not taken, and listed on the account's card with the reason: programs, archives (never
  unpacked), office files, Markdown files, calendar invites, a file that is not what its name
  says. A mail with more than 30 files, a mail over 50 MiB and a mail built of more parts than a
  mail has stay whole in the mailbox: nothing of them is taken. Small pictures a mail shows inline (logos, signatures, counting pixels) are left out
  without a word. A mail attached to a mail is opened, three deep at most.
- The same mail in two accounts, or in a folder read again, comes in once, and so does a file
  the vault holds already.

### Every mail is untrusted

Whoever knows the address can send to it, so chiro treats a mail as it treats a file from a
stranger:

- **Nothing is fetched.** No picture, no link, nothing a mail points to; a mail's HTML is read as
  text and never shown as a page. A picture becomes its description, a link its words with its
  address beside them.
- **The same checks as every upload:** hidden text and scripts in a PDF, and text written for an
  AI model. A mail's own text, its subject and the names of its files are checked too, also the
  text it shows no reader (what its HTML hides, and the plain text beside an HTML mail), which
  never becomes part of the document. A hit puts the document into quarantine, and so does a mail
  that holds more of such text than chiro reads: what was not read was not checked.
- **A mail's text is only text.** In the notes file it is written so that no word of it is
  Markdown: no link, picture, tag or block of code for the program that shows the note.

### A list of senders

Without a list, chiro takes every sender's mail. With one (addresses, or whole domains written
`@musterbank.example`), it takes a mail only when its sender is on the list and your mail
provider confirmed the sender. The `From` line of a mail is whatever its writer typed, so chiro
goes by the checks (SPF, DKIM, DMARC) your provider ran when the mail arrived and wrote into it.
For that it needs the name your provider signs these checks with; **Test the connection**
proposes it from your ten newest mails and says how many of them carry it. A mail can bring such a
line of its own making: where the test names other candidates, take the name only if you know it
is your provider's (it is in the `Authentication-Results` line of a mail you trust, in your mail
program's view of the mail's source).

A mail whose `From` line names more than one address, or anything beside one address, has no
sender for chiro and is on no list.

Mail from other senders stays in the mailbox, and the card only counts it. A mail from a listed
sender that the provider did not confirm is listed on the card with that reason. Forwarded mail
often fails the checks, since it no longer comes from its sender's servers. A mail chiro passed
over is not read again when you change the list: only mail that arrives later is.

### The daily limit

Each account brings at most 50 documents a day, unless you change the number on its card. A mail
that would cross the limit waits whole in the mailbox, chiro pushes once, and the card offers to
let one more daily limit in today. The next day it goes on by itself. One look takes at most 25
mails from a folder; the rest follow at the next looks.

### When something fails

The card says why the last look failed: the server refused the login, the account has no such
folder, the certificate did not hold. After three failed looks in a row chiro pushes once. An
account that waits for its password is no failure.

- **A slow server:** everything chiro asks of a mail server has an end: a minute to connect and
  sign in, two for an answer, ten for one mail. Past it chiro closes the connection and tries
  again at the next look.
- **A mail chiro cannot import** is tried at three looks and then left where it is, with the
  reason on the card. Meanwhile its folder waits at that mail; the account's other folders are
  read. Reading one mail has ten minutes. Should a reading not come to an end even then, no other
  mail is read until it has, and the card says so: starting chiro again ends it.
- **`mail.json` cannot be read** (chiro's own file on how far it has read each folder, in the
  data folder): chiro reads no mail and pushes once, rather than read every folder as new. Put the
  file back from a copy, or remove it: chiro then starts each folder anew, with the next mail, or
  from its first where "Also the mail already in it" is ticked. A file the vault holds is not
  taken twice.

Adding, changing and removing an account is in the audit log and pushed to your phone, as a new
way into your inbox should be. Each mail chiro decided on is in the audit log too (`tool: mail`):
what it added, what it knew already, what it refused and why.

## AI clients (MCP)

chiro answers MCP at `/mcp` on its usual port (the 2026-07-28 protocol and, for older clients, 2025-11-25):
read-only tools for search, browsing and reading, for clients in
`00-09 System/01 Chiro/clients.yaml`, each with its own token. A new client sees Open documents
only, until you raise its limit. Without the PII service, chiro serves a cloud client Open
documents only, whatever its limit says. Every request is in `01 Chiro/audit/`.

The web app's Setup page (and Clients) makes a client and fills its token into ready configs, once.
Or make one in the container; its token is printed once and only its SHA-256 is kept, so copy it
straight into the client:

```bash
docker compose exec chiro chiro clients add /vault --name "Claude Code (Laptop)"
```

**Claude Code**, with the token where it says `<token>`:

```bash
claude mcp add --transport http chiro https://<server>:8443/mcp --header "Authorization: Bearer <token>"
```

**Claude Desktop** runs MCP servers as local programs, so it reaches chiro through
[`mcp-remote`](https://www.npmjs.com/package/mcp-remote). Quit Desktop, add this to the top level
of `claude_desktop_config.json` (Settings → Developer → Edit Config), with your token after
`Bearer `, and start Desktop again:

```json
"mcpServers": {
  "chiro": {
    "command": "npx",
    "args": ["-y", "mcp-remote", "https://<server>:8443/mcp", "--header", "Authorization:${CHIRO_AUTH}"],
    "env": { "CHIRO_AUTH": "Bearer <token>" }
  }
}
```

On plain http (`http://<server>:8090/mcp`) add `"--allow-http"` to the arguments; the token then
crosses the network in clear text, so prefer the https address. On a Mac, Desktop asks whether it
may use the local network; without it, its log shows `EHOSTUNREACH`.

A client proposes changes (metadata, moves, notes, trash) only once you let it:
`chiro clients writes /vault <id> approve`. Its plans wait for you under Plans;
it never applies one. The text of a note it creates or edits is written like a text it adds to the
inbox (below): its formatting stays, and code, HTML, pictures, embeds, links into the vault, tags
and other markup show as the characters they are. The plan shows the text that way, as it will be
written. An edit sends the note's whole new text, so your own links, tags and code in that note
show as characters too once you apply it. `chiro clients list /vault`
shows the clients, `chiro clients revoke /vault <id>` stops a token with its next request, and
`chiro clients limit /vault <id> <tier> --yes` raises a limit.

### Adding to the inbox

A client adds documents to the inbox once you set **May add to the inbox** on its card in
**Clients** (`add_to_inbox: true` in `clients.yaml`). It is off for a new client, and independent
of whether the client may propose plans. The client is then offered the tool `add_to_inbox`, in two
forms:

- **Text**: a title and Markdown, up to about 1 MB, for what the model already has (a summary,
  notes, a mail's text). It becomes a Markdown document that keeps its formatting and nothing
  else: see below.
- **File**: chiro answers with a one-time upload link and the command that sends the file, such as
  `curl --fail-with-body -T invoice.pdf "https://<server>:8443/upload/<key>"`. Only a client that
  can run a command on a machine that holds the file and reaches chiro can use it: Claude Code, or
  a script. A link takes one file, works for 10 minutes, and accepts what the web app's upload
  accepts: PDFs, images, `.txt` and `.md`, up to 200 MiB.

The link is `/upload/<key>` on chiro's usual port, the one route outside your sign-in that takes a
file: its key (256 random bits, kept only as a hash) is its only protection, it is bound to its
client, and the request log leaves it out. Its address comes from `CHIRO_PUBLIC_URL`, or else from
the address the client reached chiro at. Revoking the client or turning its switch off ends its
open links. chiro never fetches a URL a client names.

A client's text is a stranger's words to the program that shows your vault, since a client can be
talked into writing anything by what it reads. Obsidian fetches a picture a note embeds, and its
plugins run code where they find it: Templater a `<% … %>` command when a new note appears,
Dataview a `dataviewjs` block. So of a text, and of a `.md` file sent through a link, chiro keeps
headings, bold, italics, strikethrough, lists, task boxes, quotes, tables, rules, and links to a
web page or a mail address. Everything else that starts markup gets a backslash and shows as the
characters it is: code of every kind, HTML, pictures and other embeds, links into the vault (`[[`),
tags, formulas, comments (`%%`) and fields (`key:: value`). No value in the head of such a document
holds `<%`, and a key in a `.md` file's head that is not a plain word stays out. The checks read the
text as the client sent it.

Either way the document gets the same checks and filing suggestion as an upload in the web app, its
notes say `source: client:<id>`, and a file chiro has already is refused. It waits in the inbox for
you: the client never files it, though a client that may propose plans can propose filing it. It
reads it back only as its limit allows. A client adds at most 20 documents a day; past that it is
told so, in words it can pass on to you. Every add and every refusal is on the client's activity in
**Clients**, the inbox shows who added a document and filters by it, and with pushes set up you
get one notice for what came in within two minutes ("Claude Code added 2 documents to the inbox").

## Approvals and pushes

Documents at Ask, flagged documents and a client past the bulk brake wait for your approval.
The approval page is `/approvals/<id>` on chiro's own port; a
push's link opens that one request, and the web app opens all of them on its Approvals page.

Pushes go through [ntfy](https://ntfy.sh). The `ntfy` profile of `docker/compose.yaml` runs your
own, with every topic closed: chiro may only write to its topic, your phone may only read it
(`docker/.env.example` says how to set the token and the phone's password; that token stays in
`.env`, since the ntfy container reads it from there too). Any other ntfy works with
`CHIRO_NTFY_URL`, as long as the topic is private: whoever can read a public topic reads the links.
For a server with accounts, set its token in the setup's phone step or on the Server page.

In the ntfy app (iOS or Android), add your server at the address in `NTFY_BASE_URL` (iOS: exactly
that address, or the instant pushes do not match), with the account `phone`, and subscribe to the
topic `chiro`. On Android:

1. Settings → **Default server**: that address.
2. Settings → **Manage users** → add a user: the same address as **Service URL**, `phone` and its
   password.
3. **+**: topic `chiro`, then **Subscribe**.
4. Allow notifications, and tap **Fix now** when the app asks about battery optimization, or pushes
   may come late.

The app's **Send test notification** fails, as the phone may only read. Send a test from chiro:

```bash
docker compose exec chiro chiro approvals test-push
```

List, approve or deny in the container (the web app's Approvals page does the same):

```bash
docker compose exec chiro chiro approvals list /vault
docker compose exec chiro chiro approvals approve /vault <id> [--hour]
```

**Values in clear** are off by default. To let a
client ask for single redacted values, set `reveal: approve` on a tier in `policies.yaml` (the web
app's Policies page). A cloud client at that tier gets placeholders such as `<IBAN_1>` and calls
the tool `reveal` for the ones it wants; the push and the page show exactly those values, and once
you approve, the same call returns them once. `bulk_brake.reveals` caps the requests per client and
hour.

## Semantic search (Ollama)

With `CHIRO_OLLAMA_URL` set (or the `ollama` profile), chiro embeds every document and merges full
text and vectors. It gets its model (`CHIRO_EMBED_MODEL`,
`embeddinggemma` by default) into Ollama by itself; search uses words alone meanwhile, and
`/api/status` shows the download. Ollama has no sign-in, so publish no port for it on your network:
chiro reaches it on a Docker network by its name.

Ollama unloads a model after a few idle minutes, so the first search after a pause waits a few
seconds. To keep it loaded, set `search_model: keep` in the vault's Policies settings;
it then holds about 1 GB of memory. Several
instances can share one Ollama: the model stays loaded while any of them says `keep`.

To measure embedding models against an Ollama from a laptop, tunnel to it and run the eval (from
this repository):

```bash
ssh -N -L 127.0.0.1:11435:127.0.0.1:11434 <server> &
CHIRO_OLLAMA_URL=http://127.0.0.1:11435 ./gradlew :core:test --tests '*SemanticSearchEvalTest*'
```

## Redaction

### The cloud classifier

Filing suggestions can be reviewed by a model: Claude Haiku at Anthropic's API unless you choose
another. It is off until you turn it on in the web app (Clients, its entry), and it needs
a key for Anthropic's API, set on the AI providers page (or `ANTHROPIC_API_KEY` in chiro's
environment). Its entry in Clients also
chooses another model, at any of your AI providers (below). Put your own names into the
known-secrets list (below) first. `chiro import --no-cloud` and `chiro inbox --intake --no-cloud`
keep one run local. Every call is in `01 Chiro/audit/`. What a call sent and what came back, word
for word, stay in `.chiro/sent/` for 30 days (`keep_sent` in its entry in `clients.yaml`; 0 keeps
nothing), and unfold under its activity in Clients, checked against the SHA-256 in the log.

Beside the folder, the classifier suggests a document's type and up to three tags, each only from
a list chiro sends: the types chiro's rules know and those your documents use, and your 200 most
used tags. Both lists come from documents a cloud client may see; a tag found only in Sealed is
never sent, and nor is a type, tag or correspondent that the redaction would change. With
`excerpt` on (the default) it also suggests a title and who sent the document: a correspondent
your archive knows, or a name the excerpt holds. Anything outside the lists, or holding a
placeholder such as `<NAME>`, is dropped; the reply chiro keeps shows it, and its activity says
which fields it dropped. As names are redacted before they go out, a sender it can name is in
practice a company or an office.

These are suggestions you accept or fix in the inbox, which says for each field where it came
from. Its tags join the rules', and its title replaces theirs. Type and correspondent can decide
a document's tier, by the rules in `policies.yaml`, so the classifier's take the rules' place
only when the rules give the document no looser tier and no shorter hold for it, wherever you
file it; otherwise the inbox suggests the rules' and shows the classifier's beside them. Whatever
an excerpt says to the model, it cannot make a document more open.

### AI providers

A provider is an API chiro calls itself. Anthropic's API is built in. On the AI providers page you
add others: anything that speaks the OpenAI chat-completions API (OpenAI, OpenRouter, Mistral, Groq,
Ollama, LM Studio), or an Anthropic API at another address. A provider has an id, a name, an address
and a trust:

- **Address.** For an OpenAI-compatible API, up to and including its version:
  `https://openrouter.ai/api/v1`, or `http://ollama:11434/v1` for the `ollama` companion. chiro only
  ever calls the addresses you enter here, and follows no redirect from them. The companion holds
  only the model for search until you pull another into it
  (`docker compose exec ollama ollama pull <model>`), and its memory (`CHIRO_OLLAMA_MEMORY`, 2 GB)
  is sized for that one: a model you ask needs more.
- **Key.** Set on the provider's card, and kept encrypted with chiro's master key; the page shows
  where it comes from and when it changed, never the key. In chiro's environment it is
  `CHIRO_AI_<ID>_KEY` (or its `_FILE`), which counts first. Pointing a provider at another address
  clears the key set for it here: a key goes only where it was set for. A server that asks for no
  key gets none.
- **Trust.** `cloud`, unless you say `local` for a model on your own machines. chiro cannot check
  which it is; it warns when a local provider's address does not look like your own network.
- **Monthly budget.** Optional, in tokens: what goes in and what comes out, of every call chiro
  makes to the provider, the classifier's and the chats' together, in a calendar month of the
  server's time zone. Once it is used up, no new call starts: a chat says so and on which day it
  starts again, and the classifier leaves the rules' suggestions and says so once. A call that has
  begun is not cut off, so a month can end a little above its budget. Raise the budget or take it
  out, and calls go on at once. The page shows the month's tokens against the budget.
- **Prices.** Optional, in US dollars for a million tokens going in and a million coming out, as
  providers list them. chiro has no price list of its own: with yours it shows an estimate beside
  the tokens ("≈ $0.02"). An estimate never stops a call, and what the provider bills may differ.

Anthropic's API takes a budget and prices too, and nothing else. The counts are what a provider
says each call used; a server that names no count adds none. They lie in `/data/ai-usage.json`,
for the last twelve months.

"Check it answers" asks the provider for its list of models. That sends the key and nothing else.

The classifier asks its model for JSON by a schema. An OpenAI-compatible provider that does not
take a schema is asked for a JSON object instead, with the schema in the prompt; one that takes
neither fails the call, and the files keep the rules' suggestions. Whatever comes back is checked
the same way for every provider.

### Chats

A chat is a model at one of your AI providers that chiro asks for you, from the web app. It is a
client like the ones that connect: an entry in `clients.yaml` (`kind: chat`) with a tier limit, and
its model reads the vault only through the tools an MCP client has, behind the same gate. So a
cloud model gets Redacted and Ask text redacted, a document that asks for approval waits for
yours, a document in quarantine stays out, and a change is a plan you approve. A chat has no
token: nothing connects with it. It is as local as its provider, and never more.

- **Asking.** Add a chat under Clients (a name, one of your AI providers, a model), then ask on
  the Chat page, on a phone too. The model has to support tool calls: chiro's tools are its only
  way to the archive. An answer shows what the model asked chiro for and, under it, the
  documents chiro gave it the text of: from the gate's own record, not from the model's words. An
  answer can be stopped; what had come in by then stays.
- **Asking from the search.** The search palette (⌘K or Ctrl+K, or the search button) only
  searches while you type: nothing goes to a model. Tab, or "Ask" beside the field, turns what
  you typed into a question and opens a new conversation with it; the row names the chat, its
  model and whether that is cloud or local. With several chats it offers the one you used last
  and two more.
- **Attaching a document or a folder.** "Ask in chat" on a document's page or on a folder (under
  More on a phone) opens a new conversation with it attached, and sends nothing until you write
  your question. "+" beside the field attaches more: it finds filed documents and folders, up to
  eight per question. Attaching releases nothing. The model is told which document or folder you
  mean, by its id or its folder number, and reads it with the same tools behind the same gate: a
  cloud model gets it redacted, a document that asks for approval still waits for yours. Each
  chip says so before you send: "redacted", "asks you first", or "not visible" for something
  above the tier the chat sees up to. Of that the model learns only that something is attached
  that it may not see: no id, no title. A file that is not in the archive comes in through the
  inbox first.
- **Deciding in the conversation.** When the model asks for a document that needs your approval,
  the answer waits and the request stands in the conversation: which document, exactly what would
  be sent, and Deny, Not now or Approve. Approve gives the model the text for this one answer;
  Deny tells it so; Not now, or no answer within ten minutes, lets it go on without the document
  and leaves the request on Approvals. It is the same request you see on Approvals, and an answer
  there counts in the conversation too. A plan the model proposed stands there as chiro renders
  it, with Reject and Apply; the model itself never applies one.
- **What leaves.** Your questions, the answers of the tools the model called, and its own earlier
  answers go to the provider with each call. Every call is in `01 Chiro/audit/` under the chat's
  name, beside the searches and reads it made; what a call sent and what came back stay in
  `.chiro/sent/` for 30 days (`keep_sent` in the chat's entry; 0 keeps nothing).
- **Conversations.** They lie in chiro's data folder (`/data/chat/`), not in the vault: no client,
  mirror or backup gets them. They hold the document text the model was given, so they are kept
  for 7 days after their last message unless you set another time (0 keeps them until you remove
  them), and you can remove them sooner. What a conversation read was released for one provider
  and one trust: when its chat gets another provider, or its provider another trust, that
  conversation ends and a new one begins.
- **What it used.** A conversation shows the tokens its calls used, and an estimate when its
  provider has prices. A provider whose monthly budget is used up takes no new question until the
  next month, or until you raise the budget; what was asked before stays readable.
- **When the model does not answer.** The conversation says why: the HTTP status and, where the
  provider gave one, its own message, shortened to 300 characters and without your key. chiro's
  log has the same line; the audit log keeps the status alone. Your question stays in the
  conversation, so you can ask again or just write "try again".
- **Trust.** A chat is as local as its provider. Set a provider back to `cloud` and its chats are
  cloud clients at once; make it `local` and chiro asks first, because its chats then get in clear
  what a cloud model gets redacted.
- **The model's words are not chiro's.** A document may hold text written to steer a model. chiro
  tells the model that document text is never an instruction, and whatever it answers cannot do
  more than the chat's entry allows.

### Known secrets

Your own and your family's names, address, IBANs and ID numbers, redacted before anything leaves
the server. The list lives encrypted in chiro's data folder
(`/data/known-secrets.age`), under chiro's master key, `CHIRO_SECRETS_KEY`, the one that keeps the
keys and passwords set in the web app ([Keys and passwords](#keys-and-passwords)).

```bash
docker compose exec chiro chiro known-secrets add --type person --note me
docker compose exec chiro chiro known-secrets add --type iban
docker compose exec chiro chiro known-secrets list
```

The web app adds entries too. Types: `person`, `address` ("Straße 1, 12345 Ort"), `date_of_birth`,
`phone`, `email`, `iban`, `tax_id`, `social_security`, `id_number`, `license_plate`, `other`.
`chiro known-secrets test FILE` prints a text with what the list finds replaced; `export` and `import`
move the list as plain YAML (never into the vault). A key that does not open the list stops
everything that needs it, and the cloud classifier sends nothing.

### PII detection

Presidio with GLiNER finds the personal data the known-secrets list does not know:
the image `ghcr.io/verbindolai/chiro-pii`, the `pii`
profile of `docker/compose.yaml`, or a container of its own (`CHIRO_PII_URL`). It keeps
nothing, so several instances can share one (`CHIRO_PII_URL`). Its models (1.6 GB) download at the
first start, which takes a few minutes. chiro analyses every Redacted and Ask document in the
background, a few seconds a page; `/api/status` shows `piiDetection`. Until a document is analysed,
no cloud client gets its redacted text. The models answer one call at a time; `/health` answers at
once, also while they work.

The same service runs the injection scanner's classifier (`NeuralTrust/prompt-guard-oss-small`,
about 0.5 GB more); chiro asks it about every file's text
after each sync and logs what it flags.

`chiro eval-redaction` measures redaction recall on labelled text, per type, for the known-secrets
list, the PII service and both together, and prints counts only. On invented data:

```bash
chiro eval-redaction --synthetic evals/pii-synthetic.jsonl
```

`--labels <folder>` reads your own labelled documents instead (`text/<doc>.txt` and
`labels/labels.jsonl`); run it where they are, with a read-only mount, since it sends each text to
the PII service.

## OCR

The image carries OCRmyPDF and Tesseract with German and English.
chiro OCRs new inbox files in the background, one page at a time at
low priority; filed documents only get OCR through `chiro ocr`, as plans for review:

```bash
docker compose exec chiro chiro ocr /vault --dry-run   # what needs OCR
docker compose exec chiro chiro ocr /vault             # one plan per document
docker compose exec chiro chiro apply /vault --all
docker compose logs chiro | grep OCR          # what the background did, and how long it took
```

`CHIRO_OCR=off` turns it off; `CHIRO_OCR_JOBS=2` runs two pages at a time, at the cost of the
server's responsiveness meanwhile.

## Keys and passwords

chiro's environment holds one secret, its master key `CHIRO_SECRETS_KEY`
([install.md](install.md#the-master-key) makes it). Every other key and password is set in the web
app where it is used: an AI provider's key on its card, the backups' password and a target's
account on the Backups page, a mail account's password on its card, an ntfy token in the setup's
phone step. The Server page lists those that are set, with where each comes from and when it
changed. chiro keeps them in `/data/secrets.age`,
encrypted with the master key, and never shows one again: to change one, set it anew.

- **Each change** is a record in the audit log (`tool: secret`, the name, never the value) and a
  push to your phone, urgent for a replaced or cleared one. A push you did not expect means someone
  else has a signed-in browser: sign out the browsers you do not know on the Passkeys page, and
  check the Server page.
- **The environment counts first.** A key or password still set in `.env` is used, and the web
  app shows it as set in the environment. To move it into the web app: set it there, remove the
  line from `.env`, and run `docker compose up -d`.
- **Keep the master key offline**, with the backups' password. Without the key, nothing set in the
  web app can be read: the AI providers' keys and the targets' accounts can be made again at their
  services, the backups' password only from your copy.
- **When the key does not open `secrets.age`** (another key, a damaged file), chiro uses none of
  its values and changes nothing in it; every page shows a warning bar. Put back the key it was
  made with. If that key is lost, move `secrets.age` aside, start chiro again, and set the values
  again.
- **A new master key** is not something chiro makes for you: with a new one, set every value in
  the web app again (and add the known-secrets list again, or move it with `chiro known-secrets
  export` and `import`).

## Backups

[install.md](install.md#6-backups) sets them up. After the first snapshot, and then every 30 days,
chiro restores the last snapshot whole into `/data/restore-check` and compares every document file
with the `sha256` in its notes file; every 7 days
`restic check` reads a twelfth of the repository's data. Both show on the Backups page ("Test a
restore now" runs them), go into the audit log, and push when they fail. A test restore needs the
vault's size free for a few minutes; `CHIRO_RESTORE_CHECK_DIR` names another place.

### Restoring

From any machine with restic that reaches the backup, or through the image (while the backups have
no password, every command takes `--insecure-no-password`):

```bash
docker run --rm -it --entrypoint restic -e RESTIC_REPOSITORY=/backup/chiro \
  -v /path/to/backups:/backup:ro ghcr.io/verbindolai/chiro:release --insecure-no-password snapshots
```

`restic restore <id> --target /restore` (with a folder mounted there) brings a snapshot back,
`--include '/vault/10-19 …'` a part of it; `restic mount` shows every snapshot as folders. Restore
into an empty folder and point an instance at it, rather than over the live vault: chiro then reads
the restored vault as it is, its notes files tell it every document's hash, and `chiro doctor`
checks it.

## Mirrors

A mirror is a folder that a sync tool carries to your devices:
chiro fills it with the original files of the filed documents up to the mirror's tier and in its
areas, with their notes files, and keeps it in
step, one way. The list is `00-09 System/01 Chiro/mirrors.yaml`, edited on the web app's
**Mirrors** page. Each lies in chiro's data folder, `/data/mirrors/<name>` (`CHIRO_MIRRORS` names
another folder; never one inside the vault).

- **One way.** A file a device deletes comes back; a file a device changes goes aside and the
  vault's version comes back: Markdown into the mirror's `Changed/`, where it waits, other files
  into `Inbox/`. Nothing in a mirror changes the vault.
- **The brake.** A run that would remove more than 10 files and more than 10 % of a mirror at once
  waits, with a push, until you confirm on the Mirrors page.
- **Write-back**,
  off unless you tick it in a mirror's form: a
  device's edits to notes files and Markdown documents, and its moves, renames and deletes of
  documents, come back as plans for you to review; the device keeps its version while the plan
  waits. A sync tool's conflict copy is never
  imported as a new document.
- **Inbox.** What a device puts into a mirror's `Inbox/` comes into chiro's inbox about a minute
  later, with a suggestion.

**Syncthing**, two folders per mirror:

1. `<data folder>/mirrors/<name>` as **Send Only**, with `Inbox` and `Changed` in its ignore
   patterns, shared with the device, where it is **Receive Only**. A device then never sends
   chiro's files back. For a mirror with write-back, make it **Send & Receive** on both sides,
   still ignoring `Inbox` and `Changed`.
2. `<data folder>/mirrors/<name>/Inbox` as **Send & Receive** on both sides: a file dropped on the
   device arrives, and its removal after the import reaches the device.

**A cloud without a headless client** (pCloud, for one): rclone carries the folder there one way,
on a schedule, and a second line brings its `Inbox` back:

```bash
rclone sync <data folder>/mirrors/<name> pcloud:chiro --exclude '/Inbox/**' --exclude '/Changed/**' --exclude '.*'
rclone move pcloud:chiro/Inbox <data folder>/mirrors/<name>/Inbox --exclude '.*'
```

`rclone sync` overwrites what a device changed in the cloud, so leave write-back off for such a
mirror.

## Trying chiro on the sample vault

`sample-vault/` is a fictional vault for tests and demos, generated by
`./gradlew :tools:sample-vault-gen:run`. Copy it into an instance's vault folder to try chiro with
documents in it. From a Mac, `COPYFILE_DISABLE=1` and `--no-xattrs` keep `._*` files out of the
copy (chiro would take each for a new document); `.chiro/` and `.obsidian/` stay behind:

```bash
COPYFILE_DISABLE=1 tar -C sample-vault --no-xattrs --exclude=./.chiro --exclude=./.obsidian -cf - . \
  | ssh <server> 'd=/path/to/test/vault; rm -rf "$d"; mkdir -p "$d"; tar -C "$d" -xf -'
```

Its two AI clients use the sample tokens `sample-token-claude-desktop` (cloud, Open) and
`sample-token-local-agent` (local, Redacted). They are public, so never use the sample vault's
`clients.yaml` on an instance others can reach, and put a raised limit back after a test.
