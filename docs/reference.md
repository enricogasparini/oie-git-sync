---
type: reference
audience: OIE administrators and pipeline engineers, looking up a setting, role, permission, endpoint or file layout
---

# Git Sync reference

This page lists the facts about the plugin for the Open Integration Engine (OIE). For steps, see [Use Git Sync](using-git-sync.md) and [Promote from a pipeline](promotion.md). For errors, see [Troubleshooting](troubleshooting.md).

## Settings in the panel

| Setting | Property | Default |
|---|---|---|
| Enable Git Sync | `enabled` | `false` |
| Node Role | `nodeRole` | `BOTH` |
| Environment Name | `environmentName` | `dev` |
| Local Repo Path | `repoPath` | `appdata/git-sync-repo` |
| Remote URL | `remoteUrl` | Blank, which keeps the repository local. A new local repository needs a first commit before the plugin can commit to it |
| Base Branch | `branch` | `main` |
| Push to remote after each commit | `pushEnabled` | `true` |
| Authentication Type | `credentialType` | `NONE` |
| Username | `credentialUsername` | Blank |
| Password / Token | `credentialPassword` | Blank. On save, blank keeps the stored value |
| Commit Author Name | `commitAuthorName` | `OIE Git Sync` |
| Commit Author Email | `commitAuthorEmail` | `gitsync@oie.local` |
| Branch Pattern | `commitBranchPattern` | `gitsync/{username}/{date}` |
| Channels | `syncChannels` | `true` |
| Code Templates | `syncCodeTemplates` | `true` |
| Global Scripts | `syncGlobalScripts` | `true` |
| Channel Groups | `syncChannelGroups` | `true` |

| Authentication type | Use it for |
|---|---|
| `NONE` | Public repositories, or no remote |
| `HTTPS_TOKEN` | A personal access token. Needs a username, even if your provider ignores it |
| `HTTPS_BASIC` | A username and password, for legacy servers only |
| `SSH_KEY` | The default SSH key of the OIE service account. See [SSH limits](../SECURITY.md#known-limitations) |

| Branch pattern token | Becomes |
|---|---|
| `{username}` | OIE username in lower case, with anything except `a-z`, `0-9` and `-` changed to `-` |
| `{date}` | Today's date on the server, such as `2026-06-15` |
| `{environment}` | Environment Name. Use it to [keep servers on separate branches](using-git-sync.md#share-a-branch-between-servers) |
| `{branch}` | Base Branch |

The last four settings (Channels, Code Templates, Global Scripts and Channel Groups) control what this node exports. Imports ignore them. Channel Groups also needs Channels turned on, and a snapshot always includes the configuration map template.

## Properties the panel does not show

| Property | Default | Purpose |
|---|---|---|
| `apiKey` | Empty (off) | Shared secret for the promotion endpoints, encrypted at rest. If the plugin cannot decrypt it, promotions and previews get a 403 until you set it again |
| `driftBranchPattern` | Empty (off) | Branch for [manual edits on production](using-git-sync.md#track-manual-edits-on-production). Takes the same tokens |
| `remoteName` | `origin` | Name of the Git remote |
| `pushRetryCount` | `3` | Number of push attempts. The plugin always makes at least one. If all fail, it undoes the commit |
| `pushRetryDelayMs` | `2000` | Wait before the second attempt. It doubles each time, up to 30 seconds |
| `lastPromotedCommit` | None | The plugin sets this after each clean promotion |
| `unfinishedImports` | None | The plugin lists [what an import did not finish](#what-an-import-leaves-unfinished) here. Do not edit it |

**Saving the settings panel clears every property in this table.** That turns off the API key check and drift tracking, and makes the next import cover everything on the base branch. That import removes no channels, libraries or groups, so one deleted in Git since the last promotion stays on the target. Set the properties again after you save the panel.

Set them through the standard OIE extension properties API:

- `GET /api/extensions/Git%20Sync/properties`
- `PUT /api/extensions/Git%20Sync/properties`

**Each `PUT` replaces the whole set.** A property you leave out returns to its default, even with `mergeProperties=true`. The one exception is the stored credential, which the plugin keeps. Read the current properties, change what you need and send them all back.

## Node roles

| Role | Tracks edits | Tasks in the panel |
|---|---|---|
| `CONTRIBUTOR` | Yes | Commit to Git, Snapshot to Git |
| `RECEIVER` | No | Import from Git, Restore from Main |
| `BOTH` | Yes | All four. Suitable for a single instance or recovery |

Test Connection and Reset Local Repo appear for every role. The role changes only the panel and the tracking, so the REST endpoints work on any node.

## Permissions

| Permission | Covers |
|---|---|
| View Status | Reading the status, log, pending changes and plugin properties |
| Manage Settings | Changing plugin properties, committing, discarding, taking snapshots, testing the connection and resetting the clone |
| Promote | Promoting and previewing |

Assign pipeline service accounts the Promote permission only.

**These permissions need an OIE extension that adds role-based access control (RBAC).** Without one, the engine lets every logged-in user call every endpoint. The plugin registers View Status and Manage Settings with the engine but not Promote, so check how your RBAC extension treats it.

## Endpoints

Every endpoint is under `/api/extensions/gitsync/` and needs an OIE login.

| Method | Path | Permission | Description |
|---|---|---|---|
| GET | `/status` | View Status | Node role, pending count across all users, last commit, error count, recent records and `unpushedBranches`: the name and commit count of each [branch with commits that never reached the remote](using-git-sync.md#find-commits-that-were-never-pushed) |
| GET | `/pending?username=X` | View Status | Pending changes for one user (current user if omitted) |
| POST | `/pending/commit?username=X&message=Y` | Manage Settings | Commits the user's pending changes to their feature branch |
| POST | `/pending/discard?username=X` | Manage Settings | Discards the user's pending changes |
| POST | `/_sync` | Manage Settings | Snapshot: exports every artefact to a `gitsync/fullsync/{date}` branch, or commits nothing if one fails |
| GET | `/log?limit=50` | View Status | Recent sync log entries. The plugin keeps the last 500 until OIE restarts |
| POST | `/_testConnection` | Manage Settings | Tests the connection to the remote |
| POST | `/_resetLocalRepo` | Manage Settings | Deletes the local clone and every pending change, then clones again |
| POST | `/promote` | Promote | Imports every artefact type from Git |
| POST | `/promote/preview` | Promote | Shows what would change without applying it |

## Promotion request

| Field | Type | Default | Description |
|---|---|---|---|
| `commitHash` | string | Tip of the base branch | Commit to promote from. The plugin resets the working tree to it, so the imported content matches the commit exactly. The request fails if the commit does not exist |
| `deploy` | boolean | `false` | Deploys the channels that imported, and any that [still wait for deployment](#what-an-import-leaves-unfinished) after an earlier import. If any part of the import fails, it deploys none and adds a warning. A channel that `overwrite` kept is not a failure, but the import does not deploy it. The engine never deploys a disabled channel, or one that is not valid on the target |
| `overwrite` | boolean | `true` | Replaces what the target holds. A request that leaves the field out gets the default. `false` keeps a channel that [may have local edits](#how-an-import-finds-local-edits), reports an error for it and lists it in `keptChannelIds`. If a changed library, code template or channel group has different content and a different revision number on the target, `false` makes the import fail and import none of that type |
| `channelIds` | set | None | Channels to promote. None means all changed channels. It filters channels only, so changed libraries, groups, global scripts and the configuration map still import in full |
| `dryRun` | boolean | `false` | Previews without applying |
| `fresh` | boolean | `false` | Recovery mode: ignores `lastPromotedCommit` and imports everything in the commit. **Restore from Main** uses it |

`lastPromotedCommit` moves on only when no part of the import fails. A failed deployment does not hold it back, and neither does a channel kept for its local edits. It also moves on after a clean promotion that used `channelIds`, so the next promotion does not pick up a channel that the filter left out. It does pick up a channel on the list below.

### What an import leaves unfinished

The plugin keeps a list of unfinished artefacts, and an import of something else does not clear it:

| On the list | Comes off the list when |
|---|---|
| Every channel, library, group and script that a failed import covered, including those it saved | No part of an import that covers it fails |
| A channel that an import kept for its local edits, and any changed channel that the same import left out because of `channelIds` | An import replaces or removes it, or finds that its content now matches Git |
| A channel saved by an import with `deploy` set to `true`, which now waits for deployment | The plugin sees that the target runs the saved version, or no longer has the channel, or will never deploy it |

The next import covers the first two kinds even if Git has not changed since, so it can bring back a channel that someone has deleted from the target. It deploys the third kind only if `deploy` is `true`. Otherwise it adds a warning that names the channels still waiting.

The import does not replace a channel on the list if an earlier import saved it and Git has not changed it since. It keeps the target's copy, with any fix made there. With `fresh`, it replaces the channel.

### How the plugin knows that a channel runs

The plugin asks the engine after each deployment, and again at the start of the next import:

| Channel on the target | Result |
|---|---|
| Runs the saved revision, started or paused | Finished |
| Holds the saved revision in the stopped state, as its initial state asks | Finished |
| Not deployed, or runs an older revision | Waits |
| Stopped, although its settings ask the engine to start or pause it | Waits, because a failed start looks the same as a channel that someone stopped |
| Not deployed, and disabled or not valid on the target | Finished, with one warning that names it. Deploy it yourself when it is ready |
| Deleted | Finished |

The plugin does not look at a finished channel again, so you can undeploy or stop it without a warning. If a waiting channel ran only between two imports, the plugin cannot know that, so the channel still waits.

An import with `fresh` covers everything in the commit. Anything on the list that Git no longer has stays there for the next ordinary import to remove.

## Promotion response

```xml
<promotionResult>
  <success>true</success>
  <commitHash>abc123...</commitHash>
  <channelsImported>2</channelsImported>
  <channelsDeployed>2</channelsDeployed>
  <keptChannelIds/>
  <records>
    <syncRecord>
      <artifactName>ADT Inbound</artifactName>
      <action>PROMOTE</action>
      <success>true</success>
    </syncRecord>
  </records>
  <errors/>
  <warnings/>
</promotionResult>
```

The example leaves out some fields. Each record also has the artefact ID and type, commit hash, message, time and any error.

| Field | Meaning |
|---|---|
| `success` | `true` if there are no errors. Everything that the request covers is on the target, and every channel to deploy runs, apart from what the warnings name |
| `keptChannelIds` | The channels that the import left as they are because they may have local edits. Each one also has an error and a failed record, so `success` is `false`. If there are as many errors as kept channels, nothing failed |

## How each artefact type imports

| Artefact | Engine call | What happens on the target |
|---|---|---|
| Channels | `ChannelController.updateChannel` | Keeps the target's metadata (enabled state and pruning settings) and tags, so promoting does not re-enable a channel that someone disabled there. Stores a channel that is not valid on the target, usually because the target lacks an extension, and adds a warning. Reports an error instead if the target already has a working copy |
| Code template libraries | `CodeTemplateController.updateLibrariesAndTemplates` | Merges with the target's unchanged libraries, so a partial promotion never deletes them. Removes a template that a changed library no longer has in Git, unless it moved to another library. Reports an error if `library.xml` lists a template that has no file, and ignores a file that it does not list. Skips a template file without code, adds a warning and keeps any copy on the target |
| Channel groups | `ChannelController.updateChannelGroups` | Merges with the target's unchanged groups |
| Global scripts | `ScriptController.setGlobalScripts` | Replaces all four if any changed. A script file missing from Git blanks that script |
| Configuration map | `ConfigurationController.setConfigurationProperties` | Adds new keys with empty values and the template's comments. Never overwrites an existing value |

An incremental import removes a channel, library or group that Git no longer has. An import with no `lastPromotedCommit`, or with `fresh`, removes none of them.

The import does not remove a deployed channel. It adds a warning that names it, and later imports do not try again.

The import also removes nothing of a type if it cannot read a changed artefact of that type from Git. For libraries and groups, it then imports none of that type either.

### How an import finds local edits

With `overwrite` set to `false`, the import replaces or removes a channel only if its content on the target is the same as one of these:

- the version in the commit to import
- the version that this server last imported

The comparison ignores the revision number, because each server counts its own. It also ignores the metadata and tags, and the counter that OIE uses to number new connectors.

**A channel that someone put back by hand to the version last imported counts as unedited**, so the import replaces it. Any older version counts as an edit.

If the channel matches neither, the import leaves it alone and reports an error. The other channels still import and deploy. This also happens to a channel that nobody edited if the target has no record of importing it, such as after you save the settings panel or use `channelIds`. To accept the version in Git, send `overwrite` as `true`.

**The engine does not check a kept channel before it deploys one that depends on it.** The import deploys the dependent channel and adds a warning that names both, because the new version may not work with the kept one.

**The check covers one server.** If several OIE servers share a database, an edit saved on another one during the import can still be lost. The same applies to an edit that a read-only database replica does not show yet.

### When the configuration map imports

The configuration map imports only when something else changed too. If its merge fails, the promotion fails.

## Git repository layout

The plugin creates this structure in the configured Git repository:

```
channels/
  {channel-id}/
    channel.xml              # Full channel XML (without environment-specific exportData)
    channel-metadata.json    # Human-readable: id, name, revision, description

code-templates/
  {library-id}/
    library.xml              # Library metadata (channel ID refs, no template bodies)
    {template-id}.xml        # Whole code template, with its name and code

global-scripts/
  deploy.js                  # Global deploy script
  undeploy.js                # Global undeploy script
  preprocessor.js            # Global preprocessor script
  postprocessor.js           # Global postprocessor script

channel-groups/
  {group-id}.xml             # Channel group (with channel ID refs only)

config-map/
  config-map-template.json   # Keys and comments only (values deliberately excluded)
```

The local clone also has a `.gitsync-pending/` directory, which holds each user's pending changes until they commit.

| Design choice | Reason |
|---|---|
| Channel ID as folder name | IDs are UUIDs that never change, so renaming a channel causes no rename noise in Git. `channel-metadata.json` gives the readable name |
| One file for each code template | Reviewers see which template changed |
| Global scripts as `.js` files | Git sites highlight the syntax, and CI pipelines can lint them |
| No configuration map values | The configuration map typically contains connection strings and credentials. You set the values in each environment |
