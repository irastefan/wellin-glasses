# CLAUDE.md — wellin-glasses

Test Android app (Kotlin, no Compose, Meta Wearables DAT 1.1.0: core, camera, speech) that sends Meta glasses photos to the
Wellin backend (`foodieai`) for the connector tool `glasses_look`. See `README.md`.

- Same backend, account and connector as the main app; no backend code here. Docs of record:
  `wellin-docs/ai-architecture/connector.md` ("Glasses vision"). Board: Wellin app board, project `W`.
- User-facing strings ship in `values` (en), `values-ru` and `values-iw` (he).
- Secrets (keystore, Meta app id / client token) never go in the repo: `local.properties` or CI secrets.
  The repo is public.
- Verify: `./gradlew assembleRelease` (CI runs it on every push).
- Do not put model identifiers in commits, PR titles/bodies, or code comments.
