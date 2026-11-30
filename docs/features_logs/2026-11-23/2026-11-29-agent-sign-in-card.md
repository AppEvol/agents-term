# Agent sign-in card ([PR #286](https://github.com/AppEvol/agents-term/pull/286))

- **Sign-in detection**: Each harness's `sign_in` module (`daemon-rs/src/harnesses/<agent>/sign_in.rs`) recognizes its CLI's signed-out output. The daemon stops the turn right away; a signed-out `agy` turn used to wait 60 seconds for a code it could not read.
- **Short error instead of the raw sign-in URL**: The failed message now says "<Agent> is not signed in on this VM." and carries `signInCommand`. The tab shows `blocked` / "Sign-in required".
- **Sign-in card in the app**: Replaces the red error with **Sign in**, which opens a terminal tab running `agy`, `claude auth login` or `codex login --device-auth` (`POST /api/tabs/:id/sign-in`), and **Retry**, which resends the last prompt.
