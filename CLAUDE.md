# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A sketch of an in-app assistant for a construction quality-control web platform: it explains to users how to work in the system (screens, steps, why an action is unavailable), using the product documentation, the user's own data through the platform API, and a knowledge base of standards and procedures. Built on the Claude Java SDK with a per-user token limit.

Talk to the user in Russian; code, comments and commit messages are in English.

## Commands

- Build: `mvn compile`
- Tests: `MONGO_URI=mongodb://127.0.0.1:27017 mvn test`. Without `MONGO_URI` the MongoDB tests are skipped, not failed.
- No MongoDB running? Start a temporary one (mongod 7 is installed; docker is not usable without sudo):
  `mongod --dbpath <tmp>/data --port 27099 --bind_ip 127.0.0.1 --fork --logpath <tmp>/mongod.log`, then `MONGO_URI=mongodb://127.0.0.1:27099`, and stop it with `mongod --dbpath <tmp>/data --shutdown`.

## Architecture (`src/main/java/com/visoft/assistant`)

- `SupportAgent`: manual agent loop on the beta Messages API (`client.beta().messages()`), model `claude-opus-5-5`, effort LOW, server-side refusal fallback (`fallbacksDefault()` + beta `server-side-fallback-2026-07-01`), at most 6 iterations per user message. Every model call goes through the budget: `countTokens` -> reserve the worst case (1.25 x input for cache writes + 5 x `maxTokens`) -> `create` -> settle by actual `usage`, or release on error. All tool results of one turn go back in one user message; tool errors go back as `isError` results.
- `system-prompt.md` (resources): one prompt for all users, cached 1 h. It must stay free of per-user data (names, dates, ids) so the cache is shared; user context comes from tools. `{{PRODUCT_DOCS}}` and `{{PRODUCT_NAME}}` are still placeholders.
- `AgentTools`: 5 tools (`get_user_context`, `get_item`, `search_my_items`, `search_knowledge_base`, `handoff_to_support`), all read-only; `handoff_to_support` only drafts a request the user sends.
- `AppApi` / `HttpAppApi`: backend calls with the current user's token, so the platform's RBAC limits what the agent sees. Endpoint contract is in the `HttpAppApi` Javadoc (`/api/assistant/...`). Validates tool input, caps results at 20,000 chars, maps HTTP errors to short messages that are safe to show the model (no backend bodies).
- `TokenBudget` / `MongoTokenBudget`: credits = input + 5 x output + 0.1 x cache reads + 1.25 x cache writes. One document per user per UTC month in `token_budgets`; reserve is a single conditional `updateOne`, so it is atomic without transactions. `releaseStale` frees reservations left by crashed processes; a late `settle` still charges usage.

## State and next steps (as of 2026-12-09)

Done: agent loop, system prompt, tools, `HttpAppApi`, `MongoTokenBudget`, 15 passing tests. Nothing has been run against the real Claude API yet (it costs money: ask first).

Next:
1. The five `/api/assistant/...` endpoints on the platform backend.
2. A scheduler calling `MongoTokenBudget.releaseStale(Duration.ofHours(1))`.
3. Product documentation for `{{PRODUCT_DOCS}}`, written per user task (role, menu path, steps, what happens next).
4. Then: an eval set of 50-100 real support questions; a web endpoint that stores the conversation history per session.

## Git

- Private GitHub repo `vlad15june/ai-agent-vi-soft`, branch `master` (keep `master`; the user decided not to rename it).
- This environment has no GitHub credentials: commit here, and the user runs `git push` from their own terminal.
