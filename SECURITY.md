---
type: explanation
audience: Anyone who runs the plugin and needs to harden a deployment, or who wants to report a vulnerability
---

# Security Policy

## Reporting a vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities. Instead, report them privately through the [private vulnerability reporting](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing-information-about-vulnerabilities/privately-reporting-a-security-vulnerability) feature on this repository.

We take security issues seriously and will investigate reports on a best-effort basis as soon as we're able. After triage we'll coordinate a fix and a disclosure timeline with the reporter.

## Supported versions

We make security fixes on `main` and publish them as new tagged releases. Older tags do not receive back-ports.

| Version | Supported |
|---|---|
| 1.0.x | Yes |

## Deployment hardening

`oie-git-sync` moves configuration between an Open Integration Engine (OIE) server and a Git remote. Regulated healthcare environments often use OIE, so operators should treat the plugin, the local repository clone and the remote credential as sensitive components.

When deploying in production:

| Area | What to do |
|---|---|
| Git credentials | Use a dedicated service account and a scoped personal access token, with `repo` write access only on the target repository. Rotate it regularly |
| Authentication type | Prefer `HTTPS_TOKEN`. The plugin supports basic auth with a password for legacy servers only |
| Node role | Production instances should be `RECEIVER`, or `BOTH` with `pushEnabled=false` if you need audit commits from production to a drift branch. This prevents the plugin from pushing manual production edits to the main trunk branch. Read [the limits of push off](#audit-commits-with-push-off) before you choose `BOTH` |
| Environments | Use distinct trunk branches or distinct repositories for each OIE environment. Do not promote the same commit automatically to multiple environments without a review gate |
| Review gates | Make promotion from Git to production a manual or pipeline-triggered step that requires a merged, approved pull request on the trunk branch. Never promote automatically and directly from a feature branch |
| Permissions | Without an extension that adds role-based access control (RBAC), any logged-in OIE user can promote. See [Permissions](docs/reference.md#permissions) |
| Logging | Treat OIE server logs as sensitive. The plugin removes embedded tokens from remote URLs before logging, but still records commit messages, channel names and usernames. Use `INFO` or higher in production, because `DEBUG` may be noisier |
| Local clone | The clone (default `appdata/git-sync-repo`) may contain channel configurations in plain XML. Restrict filesystem access to the OIE service account |
| Configuration map | The plugin deliberately never commits configuration map *values* to Git. Do not work around this. Store secrets in a dedicated secret store |

### Audit commits with push off

With `pushEnabled=false`, audit commits exist only in the local clone. Later commits to the same branch add to the earlier ones.

- **Reset Local Repo** deletes the clone and every commit in it. Protect the clone if you rely on it as an audit trail.
- Turning push on publishes a branch only at the next commit to it. A drift pattern that ends in `{date}` starts a new branch each day, so earlier days stay local until someone pushes them with Git.

## What the plugin already does

| Protection | How it works |
|---|---|
| Credentials encrypted at rest | The plugin encrypts the Git password or token with OIE's `Encryptor` before saving it to the plugin properties database. Saving again does not re-encrypt a stored value, and the console leaves the credential field blank |
| Clean URLs in logs | The plugin removes the user and token from remote URLs of the form `https://user:token@host/repo.git` before it logs them |
| No circular sync | A guard marks the thread that runs an import, so the resulting saves do not commit the same change back to Git |
| No configuration map values | The plugin writes only keys and comments to `config-map-template.json`. Values (credentials, environment secrets) never reach Git |
| Optional API key on promotion | Set the `apiKey` property (encrypted at rest) to require a second check. Callers of `/promote` and `/promote/preview` must then send a matching `X-GitSync-API-Key` header as well as passing the OIE permission check, or get a 403. The plugin also refuses with a 403 if it cannot decrypt the stored key, until you set the key again. Empty means off. [Saving the settings panel clears it](docs/reference.md#properties-the-panel-does-not-show) |
| Production drift tracking | When you set `driftBranchPattern`, manual edits on the node go to a dedicated branch such as `prod-drift/{date}` instead of a user feature branch. That gives an audit trail for out-of-band changes on production. [Saving the settings panel clears it](docs/reference.md#properties-the-panel-does-not-show) |
| No force push and no automatic `git rebase` | The plugin refuses to rewrite history on the remote. It never merges either. If the local and remote copies of a feature branch have separate commits, it stops with an error and changes neither. After someone merges and deletes a branch on the remote, it recreates the local branch from the current base tip |
| Dedicated feature branches | User commits go to `gitsync/{username}/{date}` branches (you can change the pattern). They never go directly to the trunk branch while the pattern names another branch, so a review gate stays between editor and production |
| Licence audit trail | Every Java source file has an SPDX header (a standard licence tag) for MPL-2.0 |

Channel XML may contain encrypted values, because OIE encrypts sensitive connector properties. The plugin commits these as they are, since the encryption key is specific to the server.

## JAR signing

Release ZIPs contain plain (unsigned) JARs, the Java packages that make up the plugin. Against a signed OIE release, sign `gitsync-shared.jar` and `gitsync-client.jar` before installing. Use your organisation's code-signing certificate, or a key your OpenWebStart deployments trust.

OpenWebStart launches the OIE admin console with `<all-permissions/>`, which requires a signature on every JAR on the console classpath. For this plugin, that means those two JARs.

Contributors testing against a self-built OIE can use the automated development keystore in `scripts/dev-setup.sh`, which [Local testing](docs/local-testing.md) describes. That flow is for local development only, and you must not use it in production.

## Known limitations

- The `SSH_KEY` type uses the default SSH key files of the OIE service account. The plugin has no key storage of its own, and does not add support for an SSH agent.
- SSH transport (JGit with JSch) verifies host keys against `~/.ssh/known_hosts` for the OIE service account. Add the remote's host key there before first use. Do not disable host key checking.
