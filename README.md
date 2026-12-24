<!--
type: explanation
audience: OIE administrators and developers deciding whether to use or fork the plugin, and finding the page for their next task
-->

# oie-git-sync

[![CI](https://github.com/enricogasparini/oie-git-sync/actions/workflows/ci.yml/badge.svg)](https://github.com/enricogasparini/oie-git-sync/actions/workflows/ci.yml)
[![CodeQL](https://github.com/enricogasparini/oie-git-sync/actions/workflows/codeql.yml/badge.svg)](https://github.com/enricogasparini/oie-git-sync/actions/workflows/codeql.yml)
[![Coverage gate](https://img.shields.io/badge/coverage%20gate-%E2%89%A580%25%20line%20%2F%20%E2%89%A570%25%20branch-brightgreen)](https://github.com/enricogasparini/oie-git-sync/blob/main/.github/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/enricogasparini/oie-git-sync)](https://github.com/enricogasparini/oie-git-sync/releases)
[![Licence: MPL-2.0](https://img.shields.io/badge/licence-MPL--2.0-blue)](LICENSE)
[![Java 17+](https://img.shields.io/badge/java-17%2B-orange)](https://adoptium.net/)
[![OIE 4.5.2+](https://img.shields.io/badge/OIE-4.5.2%2B-6f42c1)](https://github.com/openintegrationengine/engine)

This plugin keeps the channel configurations of an [Open Integration Engine](https://github.com/openintegrationengine/engine) (OIE) server in step with a Git repository, in both directions. OIE routes messages between healthcare systems, and each route is a channel.

With the channels in Git, a team can put each change through version control and review. A pipeline can then lint it, scan it for secrets and promote it to the next environment automatically.

## Project Status

A **sole developer** writes and maintains this plugin, and publishes it mainly for **forking**. Take it, adapt it and maintain your own copy. The [MPL-2.0 licence](LICENSE) is there for exactly that.

- There is no support commitment and no public issue tracker, and the project does not accept unsolicited pull requests (see [CONTRIBUTING.md](CONTRIBUTING.md)).
- If you need a change, fork the repository and make it. You do not need permission.
- The software comes as-is, without warranty. Test thoroughly in your own environment before any production use, particularly in healthcare settings.

## Guides

| Page | Use it to |
|---|---|
| [Use Git Sync](docs/using-git-sync.md) | Set up a node, commit changes, import from Git or recover a node |
| [Promote from a pipeline](docs/promotion.md) | Import approved changes from GitHub Actions or Azure DevOps |
| [Troubleshooting](docs/troubleshooting.md) | Find the cause of an error message and fix it |
| [Reference](docs/reference.md) | Look up a setting, node role, permission, endpoint or file in the Git repository |
| [Upgrade from 1.0.1 or earlier](docs/upgrading.md) | Upgrade the plugin, change your secrets, then check and repair code templates in Git |
| [Security policy](SECURITY.md) | Report a vulnerability, or harden a deployment |
| [Contributing](CONTRIBUTING.md) | Build and test the plugin from source |
| [Local testing](docs/local-testing.md) | Test a build against a local OIE container |
| [Development scripts](scripts/README.md) | Look up what the local testing scripts do |
| [Changelog](CHANGELOG.md) | See what each release changed |
| [Code of conduct](CODE_OF_CONDUCT.md) | See how the project handles correspondence |

## Installation

**If you run version 1.0.1 or earlier, read [the upgrade guide](docs/upgrading.md) first.** You must change the Git credential and the API key, and check your code templates in Git.

You need OIE 4.5.2 or later and Java 17 or later. To build the ZIP yourself, see [Building from source](CONTRIBUTING.md#building-from-source).

1. Download the latest `gitsync-<version>.zip` from the [Releases](https://github.com/enricogasparini/oie-git-sync/releases) page.
2. Extract the ZIP. Release ZIPs contain unsigned JARs, so for a signed OIE release, [sign the two console JARs](SECURITY.md#jar-signing) next.
3. Copy the `gitsync/` directory into your OIE `extensions/` directory.
4. Restart OIE.
5. In the admin console, open **Settings > Git Sync** and [set up the node](docs/using-git-sync.md#set-up-a-node).

## How it works

### Direction A: OIE to Git

Users drive this direction. When someone saves or removes a channel or a code template library (a set of shared scripts), the plugin adds it to that user's **pending changes** and commits nothing yet. Saving a single code template adds its whole library.

When ready, the user clicks **Commit to Git** in the admin console. All their pending changes go into one commit on their own feature branch, `gitsync/{username}/{date}` by default. The plugin then pushes the branch to the remote, such as GitHub, Azure DevOps, GitLab or Bitbucket.

**Snapshot to Git** is a full export. It writes every channel, code template, global script and channel group, plus the keys and comments of the configuration map but never the values, to a separate `gitsync/fullsync/{date}` branch.

### Direction B: Git to OIE

Pipelines drive this direction through a REST endpoint, and users can run the same import from the admin console. The plugin compares Git with the last commit it promoted and imports only what changed.

The import covers every artefact type. It keeps each channel's enabled state, pruning settings and tags, and existing configuration map values. The [reference](docs/reference.md#how-each-artefact-type-imports) says what it replaces or deletes.

A channel that someone disabled on production stays disabled after a promotion. The console always shows a preview before it applies anything.

An import never adds to the pending changes, which prevents circular commits.

### A typical change

1. A developer edits one or more channels in the development OIE. Each save joins that developer's pending changes.
2. The developer clicks **Commit to Git**, and the plugin commits and pushes a feature branch.
3. The developer opens a pull request from the feature branch to `main`.
4. The CI pipeline runs XML validation, secrets scanning and linting. You build this pipeline yourself.
5. A reviewer approves and merges the pull request.
6. A pipeline that runs after the merge [calls the promotion endpoint](docs/promotion.md) on the production OIE.
7. The production OIE fetches from Git and imports the changed channels.

## The settings panel

![Git Sync settings panel in the OIE admin console](docs/images/git-sync-settings.png)

*The Git Sync settings tab on a contributor node. The Password / Token field is intentionally blank. The plugin encrypts the stored credential and the console never shows it, so blank means "keep the existing token". A tick box removes it.*

## Known Limitations

| Limit | What it means for you |
|---|---|
| Some changes need a snapshot | OIE gives plugins no signal when someone saves global scripts, channel groups or the configuration map. The plugin exports those only through **Snapshot to Git**, and never lists them as pending changes |
| Passwords in channels go to Git | OIE does not encrypt connector passwords, and neither does the plugin. [Keep them out of your channels](SECURITY.md#passwords-in-channels) |
| No permissions in stock OIE | Without an access-control extension, every logged-in user can use every part of the plugin. See [Permissions](docs/reference.md#permissions) |
| Commits made with push off exist only in the local clone | See [when commits reach the remote](docs/using-git-sync.md#when-commits-reach-the-remote). **Reset Local Repo** deletes them |
| Channel edits from different servers do not combine | See [Share a branch between servers](docs/using-git-sync.md#share-a-branch-between-servers) before you point more than one contributor node at the same repository |
| A restore does not bring back everything | Git has no record of some channel settings, such as the enabled state and message pruning. See [Recover a node](docs/using-git-sync.md#recover-a-node) |
| Single node only | OIE does not currently support clustering. If it did, the plugin would need a designated sync primary or distributed locking. Imports support only [one server for each database](docs/reference.md#use-one-server-for-each-database) |
| One console connection at a time | The Mirth admin client uses a global static `PlatformUI.MIRTH_FRAME` reference. If a launcher such as Ballista runs several server connections in the same JVM, they may share client state. Avoid having two open at once, or use a launcher that starts a fresh JVM for each connection, such as OpenWebStart or direct `javaws` |

## Licence

The licence is the [Mozilla Public License 2.0](LICENSE), matching the OIE project.
