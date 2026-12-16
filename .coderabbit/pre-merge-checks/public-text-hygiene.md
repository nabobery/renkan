---
id: public-text-hygiene
name: Public text hygiene
mode: warning
report: platform
---

Read the pull request title and description, the commit messages, and the text
the pull request adds to tracked files.

Fail if any of them contains:

- an attribution or co-author line that credits an AI assistant or code generator;
- an absolute path from a person's computer, such as one under a home directory;
- a credential, token or signing key;
- a link to, or a quotation from, a directory that `.gitignore` lists under
  "Private working notes".

Also fail if the pull request adds a file that `.gitignore` excludes. Naming
`local.properties` or a `build/` output path in documentation is fine.

Naming a tool in order to configure or document it is not attribution, so
`AGENTS.md`, `.agents/` and `.coderabbit/` may name tools. Example values in tests
are not credentials.

Say which kind of text was found and where, without repeating a private value. If
the commit messages cannot be read, say so in the result instead of claiming that
they were checked.
