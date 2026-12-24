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
| Permissions | **Stock OIE enforces no permissions.** Every logged-in user can call every operation of the plugin. That includes promoting and replacing the API key. If that is too much, install an extension that adds role-based access control (RBAC). See [Permissions](docs/reference.md#permissions) |
| Passwords in channels | A password typed into a channel goes to Git in clear. [Keep it out of the channel](#passwords-in-channels) before you connect the server to Git |
| Logging | Treat OIE server logs as sensitive, because the plugin records commit messages, channel names and usernames. Use `INFO` or higher in production, because `DEBUG` may be noisier |
| Local clone | The clone (default `appdata/git-sync-repo`) may contain channel configurations in plain XML. Restrict filesystem access to the OIE service account |
| Configuration map | The plugin deliberately never commits configuration map *values* to Git. Do not work around this. Store secrets in a dedicated secret store |

### Passwords in channels

**The plugin does not encrypt or remove passwords in channels.** OIE stores connector settings as clear text, so a database, SFTP, email or HTTP password in a connector goes into `channel.xml` in clear. So does a secret written into a script or code template. Anyone who can read the repository can read it.

1. Put each secret in the configuration map, and refer to it from the channel, such as `${db.password}`. The plugin never sends configuration map values to Git.
2. Add a secret scan to the pipeline that checks each pull request.
3. If a password is already in Git, change it. Removing it from the channel leaves it in the history.

### Audit commits with push off

With `pushEnabled=false`, audit commits exist only in the local clone. Later commits to the same branch add to the earlier ones.

- **Reset Local Repo** deletes the clone and every commit in it. Protect the clone if you rely on it as an audit trail.
- Turning push on publishes a branch only at the next commit to it. A drift pattern that ends in `{date}` starts a new branch each day, so earlier days stay local until someone pushes them with Git.

## What the plugin already does

| Protection | How it works |
|---|---|
| Credentials encrypted at rest | The Git password or token and the API key each have [their own operation](docs/reference.md#set-the-credential-and-the-api-key), which encrypts the value with OIE's `Encryptor` before storing it. The engine's event log records that someone changed it, but not the value. If the server cannot encrypt it, the plugin refuses to store it |
| No sign-in with an unreadable credential | If the server cannot decrypt the stored credential, the plugin does not contact the remote, and each Git operation gives an error |
| No secrets in the remote URL | The panel refuses a URL of the form `https://user:token@host/repo.git`. If one arrives another way, the plugin moves the token to the encrypted credential and stores the URL without it |
| No symbolic links | The clone holds a link in the repository as a small text file, so a link cannot lead the plugin to a file outside the clone |
| Imports only from the base branch | A promotion can name a commit, but only by its full hash and only if the base branch contains it. The console imports the commit that the user previewed |
| No circular sync | A guard marks the thread that runs an import, so the resulting saves do not commit the same change back to Git |
| No configuration map values | The plugin writes only keys and comments to `config-map-template.json`. Values (credentials, environment secrets) never reach Git |
| Optional API key on promotion | Set the `apiKey` property (encrypted at rest) to require a second check. Callers of `/promote` and `/promote/preview` must then send a matching `X-GitSync-API-Key` header as well as passing the OIE permission check, or get a 403. Changing the key gives nobody the Promote permission. The plugin also refuses with a 403 if it cannot decrypt the stored key, until you set the key again. No key means no check |
| Production drift tracking | When you set `driftBranchPattern`, manual edits on the node go to a dedicated branch such as `prod-drift/{date}` instead of a user feature branch. That gives an audit trail for out-of-band changes on production |
| No force push and no automatic `git rebase` | The plugin refuses to rewrite history on the remote. It never merges either. If the local and remote copies of a feature branch have separate commits, it stops with an error and changes neither. After someone merges and deletes a branch on the remote, it recreates the local branch from the current base tip |
| Dedicated feature branches | User commits go to `gitsync/{username}/{date}` branches (you can change the pattern). They never go directly to the trunk branch while the pattern names another branch, so a review gate stays between editor and production |
| Licence audit trail | Every Java source file has an SPDX header (a standard licence tag) for MPL-2.0 |

Encryption protects a copy of the database or a configuration backup. It does not protect a secret from people who can edit channels on the same server, because their scripts run inside the engine. Give the service account only the access that the plugin needs.

**A secret sent with the other settings is not protected.** The engine writes a whole settings save to its event log before the plugin sees it. The plugin encrypts the stored value at once, but the event log keeps the original. If a script does this, change the script and then the secret.

## JAR signing

Release ZIPs contain plain (unsigned) JARs, the Java packages that make up the plugin. Against a signed OIE release, sign `gitsync-shared.jar` and `gitsync-client.jar` before installing. Use your organisation's code-signing certificate, or a key your OpenWebStart deployments trust.

OpenWebStart launches the OIE admin console with `<all-permissions/>`, which requires a signature on every JAR on the console classpath. For this plugin, that means those two JARs.

Contributors testing against a self-built OIE can use the automated development keystore in `scripts/dev-setup.sh`, which [Local testing](docs/local-testing.md) describes. That flow is for local development only, and you must not use it in production.

## Known limitations

- The `SSH_KEY` type uses the default SSH key files of the OIE service account. The plugin has no key storage of its own, and does not add support for an SSH agent.
- **The SSH library does not support Ed25519 keys, and signs with RSA keys in an old way (SHA-1) that many Git hosts refuse.** Use `HTTPS_TOKEN` with those hosts, or try an ECDSA key. We have not tested the plugin against a live SSH host.
- SSH transport (JGit with JSch) verifies host keys against `~/.ssh/known_hosts` for the OIE service account. Add the remote's host key there before first use. Do not disable host key checking.
