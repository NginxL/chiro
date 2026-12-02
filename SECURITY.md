# Security

chiro guards private documents, so security reports are welcome and handled first.

## Reporting a vulnerability

Please report it privately, through GitHub: on this repository's **Security** tab, **Report a
vulnerability**. Do not open a public issue, and do not include real documents or personal data;
a reproduction on the synthetic `sample-vault/` is best.

You can expect an answer within a week. Once a fix is released, the advisory is published with
credit to you, unless you prefer otherwise.

## What counts

Anything that lets a client, a synced device or someone on the network see or change more than
chiro's gate allows, for example:

- a client reading a document above its tier limit, or unredacted text of a Redacted document;
- a change applied without the owner's approval;
- signing in to the web app or the owner's API without a passkey;
- hidden text or injected instructions in a document reaching a model;
- secrets (tokens, keys, the known-secrets list) leaking into logs, the vault or responses.

## Supported versions

Fixes go into the latest release. chiro has one owner per instance and no hosted service; keep your
instance on the current `release` image.
