# AI Coding Agent Rules

## Project

`Rin` is a Java 25 (Gradle, Kotlin DSL) TDLib userbot continuing the Raine fork,
itself rewritten from [Alex2772/kuni](https://github.com/Alex2772/kuni).
Architecture and setup live in [README.md](README.md) and `docs/`.

Language directive: instructions here are in English; **code comments, documentation,
and commit messages MUST be in Russian**.

## Commands

- Targeted tests while iterating: `./gradlew test --tests '*ClassName*'`
- Full check once before finishing or committing: `./gradlew check`
- Distribution build (only on request): `./gradlew installDist`

Do not pass `--no-daemon` locally (CI uses it). Do not run the full test suite
after every small edit when a targeted run covers the change.

## Workflow & Hygiene

- **Read-only recon:** on questions, idea reviews, or log analysis, do not edit
  files or create branches. Write code only on an explicit command.
- **Test contract:** pair new code with new tests; drive behavior changes
  red → green. Never weaken, delete, or rewrite a failing existing test without
  explicit owner approval. Update an existing test only when its contract changed.
  No real `Thread.sleep` or network in unit tests; use stubs.
- **Cohesion over line count:** aim for one cohesive subdomain per file. Treat
  `.java` size limits (`warn > 800`, `fail > 1200` for `src/main/java` and
  `src/test/java`) as tripwires, not quotas. Do not fragment cohesive 600–950-line
  modules (e.g., `OpenAiCompatibleClient`, `StickerTools`), and do not add
  single-call helpers, registry files, unrequested config keys, or unnecessary new
  classes when a task can be solved cleanly inline in a few lines.
- **Separate splits from fixes:** never mix bugfixes or optimizations into a
  behavior-preserving split commit.
- **Minimal diff:** keep formatting and neighboring code, imports, and methods
  untouched; prefer early `return` or `if` wrappers over restructuring branches.
  No drive-by refactoring.
- **Comments & errors:** no obvious Javadoc or verbose explanations; allow only
  one-line Russian comments for non-obvious traps. Never write empty `catch`
  blocks or silently return `null`/empty collections on unexpected failures —
  log explicitly or rethrow.
- **Clarify ambiguity:** if a requirement is ambiguous or has a fork, ask briefly
  before writing code.

## Triggered Self-Checks

- **Recon / bugs:** never guess behavior from method names or comments; trace the
  call chain to the actual side effect (network, disk, external API, lock).
- **LLM / context failures:** inspect the full request/response dump (system
  prompt, unchanged history tail, and previous-day rotated logs), not just the
  delta, before proposing fixes.
- **Shared-state edits** (history, queues, caches, lists): grep all readers and
  verify with live tests that (1) partial inserts/deletes preserve pairing, order,
  indices, and cursors, and (2) readers never see corrupt state between write and
  deferred cleanup (overflow, error, shutdown).
- **New features:** verify the worker thread is never blocked by synchronous
  waits, and respect existing budgets, caches, and `Retention` cleanup rules.
- **Mutation / blind-spot analysis:** run only on explicit owner request or
  during audits of critical nodes. When run, a surviving mutation in new code is
  a coverage gap, not a pass — either strengthen the test or explicitly report
  the section that cannot be unit-tested without a live environment.

## Git & Commits

- **Read-only git** (`status`, `log`, `diff`, `show`, `blame`, `fetch`) is
  allowed without asking.
- **Mutating git** (`add`, `commit`, `merge`, `rebase`, `tag`, `push`, `stash`,
  branch deletion) requires explicit owner approval for that specific step. Never
  chain `commit + push` unless both are requested; `push` approval does not carry
  over to future commits.
- **Remotes:** private `rin/main` is the working line. Public `fork/master` is
  pushed only on explicit order after verifying no live `config.properties` values
  or secrets appear in the diff. `origin` and `upstream` are read-only sources.
- **Clean history:** one logical step = one commit. Put multi-step tasks and
  TDD/mutation work on an isolated branch from `main`, merge back via `--ff-only`,
  then delete the branch; small targeted fixes, tests, or docs may be committed
  directly to `main` with owner agreement. Avoid merge commits (`--ff-only` /
  `rebase`; `merge --squash` is allowed only for a messy branch of a single
  feature, never to mix split and fix phases). Fold follow-up fixes to a fresh
  feature via `amend` or `squash` before integrating.
- **Docs in sync:** update `docs/fork-features.md` and `config.properties.example`
  in the same commit as behavior changes — no separate `docs:` commits for features.
  Rebuilding the live bot copy is a separate agreement with the owner.
- **Commit message format (Russian):** required prefix `[+]` (feature), `[*]`
  (fix/behavior change), `[-]` (removal), `[=]` (docs/tests/chores without
  behavior change), followed by one short human sentence in Russian describing
  what became visible or stopped breaking. No `Co-Authored-By` or AI signatures,
  no `fix`/`update`/`правки по ревью`, no stack traces, no file lists.

## Do Not Touch

- Never commit or reveal secrets (`api_id`, `api_hash`, model keys, MTProto proxies)
  or personal files: `config.properties`, `data/`, `session/`, `prompts/`,
  `cache/`, `logs/`.
- Edit prompt templates only in `prompts-example/`; live `prompts/` stays untracked.
- Never rename the `ru.rainedev.raine` package or `raine.*` system properties.
- Respect built-in budgets (sleep/`Rest`, `sleep_consolidation_max_requests`,
  `sleep_consolidation_max_tokens`, anti-repeat). Keep chances, retry delays, and
  failure pauses as hardcoded constants unless the owner explicitly requests config keys.
- Do not add Docker, the official Bot API instead of TDLib, or profile files for
  other AI tools without an explicit request.
- Tests must never delete or overwrite owner files (`data/`, `config.properties`).
