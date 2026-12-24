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
| Node Role | `nodeRole` | `BOTH`. The plugin refuses a save with any role other than `CONTRIBUTOR`, `RECEIVER` or `BOTH` |
| Environment Name | `environmentName` | `dev` |
| Local Repo Path | `repoPath` | `appdata/git-sync-repo`. Give each server [a folder of its own](#use-a-folder-of-its-own-for-the-clone) |
| Remote URL | `remoteUrl` | Blank, which keeps the repository local. Do not put a user name or token in the URL |
| Base Branch | `branch` | `main` |
| Push to remote after each commit | `pushEnabled` | `true` |
| Authentication Type | `credentialType` | `NONE` |
| Username | `credentialUsername` | Blank |
| Password / Token | `credentialPassword` | Blank. In the panel, blank keeps the stored value. To clear it, change the type to `NONE` or `SSH_KEY` and tick **Remove the stored password or token** |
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

### Use a folder of its own for the clone

**The plugin takes over the folder in Local Repo Path, so never name one that anything else uses.** If the folder already holds a Git repository, even one of another project, a save changes that repository's remote to **Remote URL**. The next Git operation then replaces its tracked files, and work that nobody committed is lost.

When the plugin opens the folder, it also deletes each Git lock file that is older than the start of this server. It cannot tell whether another program or a second server still holds that lock.

## Properties the panel does not show

| Property | Default | Purpose |
|---|---|---|
| `apiKey` | Empty (off) | Shared secret for the promotion endpoints, encrypted at rest. [Set it with its own operation](#set-the-credential-and-the-api-key). If the plugin cannot decrypt it, promotions and previews get a 403 until you set it again |
| `driftBranchPattern` | Empty (off) | Branch for [manual edits on production](using-git-sync.md#track-manual-edits-on-production). Takes the same tokens |
| `remoteName` | `origin` | Name of the Git remote |
| `pushRetryCount` | `3` | Number of push attempts. The plugin always makes at least one. If all fail, it undoes the commit |
| `pushRetryDelayMs` | `2000` | Wait before the second attempt. It doubles each time, up to 30 seconds |
| `remoteTimeoutSeconds` | `30` | How long a Git operation waits for a host that sends nothing, from 1 to 3600 seconds. Raise it if a slow host often times out |
| `lastPromotedCommit` | None | The plugin sets this after each clean promotion |
| `unfinishedImports` | None | The plugin lists [what an import did not finish](#what-an-import-leaves-unfinished) here. Do not edit it |

Saving the settings panel leaves these properties as they are. Except for `apiKey`, set them through the standard OIE extension properties API:

- `GET /api/extensions/Git%20Sync/properties`
- `PUT /api/extensions/Git%20Sync/properties`

A `PUT` changes only what you send, with or without `mergeProperties=true`:

| In the request | Result |
|---|---|
| The property has a value | The plugin stores it |
| The property is empty | The plugin clears it. That includes `credentialPassword` and `apiKey` |
| The property is missing | The plugin keeps the stored value |

The plugin ignores any value that you send for `lastPromotedCommit` or `unfinishedImports`, because only an import changes them.

If the plugin cannot store the settings safely, it keeps the earlier ones and returns an error.

**If you restore a server configuration, restart OIE before you save these settings.** Until then, the plugin works with the settings from before the restore, and a save writes those back.

### Set the credential and the API key

Each secret has its own operation, which takes the value as the body of the request:

```bash
curl -X POST https://prod-oie:8443/api/extensions/gitsync/apiKey \
  -u admin-user \
  -H "X-Requested-With: XMLHttpRequest" \
  -H "Content-Type: text/plain" \
  --data-binary @api-key.txt
```

Use `/credential` in the same way for the Git password or token. The panel does this for you when you type a credential and save. `/credential/_clear` and `/apiKey/_clear` remove the stored value. None of these calls contacts the remote.

**Do not send a new secret in the properties `PUT`.** The engine writes that request to its event log in clear, where it stays after the plugin has encrypted the stored value. You can send back an encrypted value that you read from the same server.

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
| Manage Settings | Changing plugin properties, the credential and the API key, committing, discarding, taking snapshots, testing the connection and resetting the clone |
| Promote | Promoting and previewing |

Assign pipeline service accounts the Promote permission only.

**Stock OIE enforces none of these permissions.** It lets every logged-in user call every endpoint. The plugin registers all three with the engine, and an extension that adds role-based access control (RBAC) has to enforce them.

| With such an extension | What to know |
|---|---|
| The API key and Promote are separate | A new API key does not let anyone promote without the Promote permission. In stock OIE, any user can replace the key and then promote |
| Manage Settings is as powerful as Promote | It can change the remote URL and base branch, and so what the next promotion imports. Give it only to people you trust with production |
| Manage Settings covers every user's pending changes | See [Act on another user's changes](#act-on-another-users-changes) |

### Act on another user's changes

The `username` parameter of `/pending/commit` and `/pending/discard` lets the caller act for someone else. A changed channel can then still reach Git if its editor is away. The commit has the editor as its author. The plugin adds a `Committed-by:` line with the caller's name to the message, and the engine's event log records both users.

**The plugin cannot limit this to chosen users.** The engine checks only that the caller has Manage Settings, and stock OIE does not check that.

## Endpoints

Every endpoint is under `/api/extensions/gitsync/` and needs an OIE login.

| Method | Path | Permission | Description |
|---|---|---|---|
| GET | `/status` | View Status | Node role, pending count across all users (without any user whose list the plugin cannot read), last commit, error count, recent records and `unpushedBranches`: the name and commit count of each [branch with commits that never reached the remote](using-git-sync.md#find-commits-that-were-never-pushed). While a clone runs, `cloning` is `true` and the branch details do not change |
| GET | `/pending?username=X` | View Status | Pending changes for one user (current user if omitted) |
| POST | `/pending/commit?username=X&message=Y` | Manage Settings | Commits the user's pending changes to their feature branch |
| POST | `/pending/discard?username=X` | Manage Settings | Discards the user's pending changes |
| POST | `/_sync` | Manage Settings | Snapshot: exports every artefact to a `gitsync/fullsync/{date}` branch, or commits nothing if one fails |
| GET | `/log?limit=50` | View Status | Recent sync log entries. The plugin keeps the last 500 until OIE restarts |
| POST | `/credential` | Manage Settings | [Encrypts and stores](#set-the-credential-and-the-api-key) the Git password or token in the request body |
| POST | `/credential/_clear` | Manage Settings | Removes the stored password or token |
| POST | `/apiKey` | Manage Settings | Encrypts and stores the API key in the request body |
| POST | `/apiKey/_clear` | Manage Settings | Removes the API key, which turns the check off |
| POST | `/_testConnection` | Manage Settings | Tests the connection to the remote |
| POST | `/_resetLocalRepo` | Manage Settings | Clones again, then replaces the local clone and deletes every pending change. If the clone fails, it changes nothing |
| POST | `/promote` | Promote | Imports every artefact type from Git |
| POST | `/promote/preview` | Promote | Shows what would change without applying it |

## Promotion request

| Field | Type | Default | Description |
|---|---|---|---|
| `commitHash` | string | Tip of the base branch | Commit to promote from, as a full 40-character hash. The plugin resets the working tree to it, so the imported content matches the commit exactly. The request fails if the commit is not on the base branch |
| `deploy` | boolean | `false` | Deploys the channels that imported, and any that [still wait for deployment](#what-an-import-leaves-unfinished) after an earlier import. If any part of the import fails, it deploys none and adds a warning. A channel that `overwrite` kept is not a failure, but the import does not deploy it. The engine never deploys a disabled channel, or one that is not valid on the target |
| `overwrite` | boolean | `true` | Replaces what the target holds. A request that leaves the field out gets the default. `false` keeps a channel that [may have local edits](#how-an-import-finds-local-edits), reports an error for it and lists it in `keptChannelIds`. If a changed library, code template or channel group has different content and a different revision number on the target, `false` makes the import fail and import none of that type |
| `channelIds` | set | None | Channels to promote. None means all changed channels. It filters channels only, so changed libraries, groups, global scripts and the configuration map still import in full |
| `dryRun` | boolean | `false` | Previews without applying |
| `fresh` | boolean | `false` | Recovery mode: ignores `lastPromotedCommit` and imports everything in the commit. **Restore from Main** uses it |

`lastPromotedCommit` moves on only when no part of the import fails. A failed deployment does not hold it back, and neither does a channel kept for its local edits. It also moves on after a clean promotion that used `channelIds`. The plugin puts each changed channel that the filter left out on the list below, so a later promotion still picks it up.

If this server's last imported commit is missing from the repository, or shares no history with the commit to import, the import treats Git as a new repository. This happens if you change the remote URL to another repository. The import covers everything in the commit, removes nothing from the target and adds a warning.

### What an import leaves unfinished

The plugin keeps a list of unfinished artefacts, and an import of something else does not clear it:

| On the list | Comes off the list when |
|---|---|
| Every channel, library, group and script that a failed import covered, including those it saved | No part of an import that covers it fails |
| Anything that Git deleted since the last import, if the import used `fresh` | An ordinary import, without `fresh`, removes it |
| A channel that an import kept for its local edits, and any changed channel that an import left out because of `channelIds` | An import replaces or removes it, or finds that its content now matches Git |
| A channel saved by an import with `deploy` set to `true`, which now waits for deployment | The plugin sees that the target runs the saved version, or no longer has the channel, or will never deploy it |

The next import covers all of these even if Git has not changed since, so it can bring back a channel that someone has deleted from the target. It deploys a waiting channel only if `deploy` is `true`. Otherwise it adds a warning that names the channels still waiting.

The import does not replace a channel on the list if an earlier import saved it and Git has not changed it since. It keeps the target's copy, with any fix made there, and a warning names the channel if that copy differs from Git. With `fresh`, it replaces the channel.

An import with `channelIds` names in a warning every unfinished channel that it left out. So does its preview.

After each save, the plugin reads the list back. An import adds a warning if what it reads differs from what it saved, because after a restart the server may no longer know what it still has to finish.

### How the plugin knows that a channel runs

The plugin asks the engine after each deployment, and again at the start of the next import:

| Channel on the target | Result |
|---|---|
| Runs the saved revision, started or paused | Finished |
| Holds the saved revision in the stopped state, as its initial state asks | Finished |
| Not deployed, or runs an older revision | Waits |
| Stopped, although its settings ask the engine to start or pause it | Waits, because a failed start looks the same as a channel that someone stopped |
| Not deployed, and disabled or not valid on the target | Finished, with one warning that names it. If an earlier version was running, it no longer is, and a second warning says so. Deploy the channel yourself when it is ready |
| Deleted | Finished |

The plugin does not look at a finished channel again, so you can undeploy or stop it without a warning. If a waiting channel ran only between two imports, the plugin cannot know that, so the channel still waits.

Because `fresh` never removes anything, a warning names each deletion in Git that is still to do. The next ordinary import makes those deletions.

## Promotion response

```xml
<promotionResult>
  <success>true</success>
  <commitHash>0123456789abcdef0123456789abcdef01234567</commitHash>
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
| `success` | `true` if there are no errors. The target then has everything that the request covers, and every channel to deploy runs, apart from what the warnings name. Read them, because they also name what the target keeps that differs from Git |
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

The import refuses a file that holds the ID of another artefact, such as a `channel.xml` in the folder of a different channel. It skips a folder or file whose name is not a valid ID, and adds a warning.

The import does not remove a deployed channel. It adds a warning that names it, and later imports do not try again.

The import also removes nothing of a type if it cannot read a changed artefact of that type from Git. For libraries and groups, it then imports none of that type either.

### When a code template changes

The engine builds the code of a template into a channel only when it deploys the channel. After an import changes a library, the deployed channels that it applies to still run the old code.

**The import does not deploy those channels again, because that is your choice.** It adds one warning that names them, and leaves out the channels that it deploys itself. A library applies to the channels that it lists, and to any it does not list if it includes new channels. The warning can name a channel that does not call the changed template.

### How an import finds local edits

With `overwrite` set to `false`, the import replaces or removes a channel only if its content on the target is the same as one of these:

- the version in the commit to import
- the version that this server last imported

The comparison ignores the revision number, because each server counts its own. It also ignores the metadata and tags, and the counter that OIE uses to number new connectors.

**A channel that someone put back by hand to the version last imported counts as unedited**, so the import replaces it. Any older version counts as an edit.

If the channel matches neither, the import leaves it alone and reports an error. The other channels still import and deploy. This also happens to a channel that nobody edited if the target has no record of importing it, such as after you point the plugin at another repository. To accept the version in Git, send `overwrite` as `true`.

**The engine does not check a kept channel before it deploys one that depends on it.** The import deploys the dependent channel and adds a warning that names both, because the new version may not work with the kept one.

An edit that a read-only database replica does not show yet can still be lost.

### Use one server for each database

**Imports support only one OIE server for each database.** Each server keeps its own copy of `lastPromotedCommit` and `unfinishedImports` in memory, and reads the stored values only when it starts. If two servers share a database and both import, each one overwrites the record of the other. An edit that someone saves on another server during an import can also be lost.

### Run one import at a time

Send the next import after the last one has finished, and do not save the settings during an import. If two imports deploy the same channel together, one can report a failed deployment although the channel runs. The next import asks the engine again.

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

The local clone also has a `.gitsync-pending/` directory, which holds each user's pending changes until they commit. Each user's folder has a `manifest.json` that lists the changes, and a copy of each channel and library.

| Design choice | Reason |
|---|---|
| Channel ID as folder name | IDs are UUIDs that never change, so renaming a channel causes no rename noise in Git. `channel-metadata.json` gives the readable name |
| One file for each code template | Reviewers see which template changed |
| Global scripts as `.js` files | Git sites highlight the syntax, and CI pipelines can lint them |
| No configuration map values | The configuration map typically contains connection strings and credentials. You set the values in each environment |
