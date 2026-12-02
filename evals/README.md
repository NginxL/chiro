# Evals

Sets of questions with known answers, run against chiro on every release so search and Q&A
quality are measured, not guessed.

| File | Over | Used by |
|------|------|-----------|
| [search-questions.yaml](search-questions.yaml) | `sample-vault/` | the search eval, Q&A over MCP |
| [injection-corpus/](injection-corpus/) | its own 140 invented PDFs with planted prompt injections | the injection checks |
| [pii-synthetic.jsonl](pii-synthetic.jsonl) | invented German snippets with labelled personal data | `chiro eval-redaction --synthetic` |

Questions refer to documents by their `sample:` key, which the generator writes into every
notes file of the sample vault, so they survive renames and regeneration.

## What is not here

Evals built from real documents (personal-data labels for the redaction recall eval, the
50-question personal Q&A set) never enter this repository. They live on the server or in the
git-ignored `evals-private/` folder, and only their aggregate scores are recorded.

`RealVaultEvalTest` runs a private search eval: full text against hybrid search on a folder of
real documents, which it only reads (index and embeddings go to a cache folder outside it).
Questions name documents by vault-relative path. See the test's comment for the environment
variables.
