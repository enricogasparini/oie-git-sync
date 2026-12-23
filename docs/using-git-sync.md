---
type: how-to
audience: OIE administrators and channel developers, who need to set up a node, move changes to and from Git or fix a problem
---

# Use Git Sync

This guide covers the work you do in the admin console of the Open Integration Engine (OIE). To import from a pipeline, see [Promote from a pipeline](promotion.md). The [reference](reference.md) lists every setting and its default.

| To | Go to |
|---|---|
| Connect an OIE server to Git | [Set up a node](#set-up-a-node) |
| Send your channel edits to Git | [Commit your changes](#commit-your-changes) |
| Capture everything in OIE | [Export everything](#export-everything) |
| Bring approved changes into this server | [Import from Git](#import-from-git) |
| Keep a channel out of Git | [Exclude channels from Git](#exclude-channels-from-git) |
| Audit edits on production | [Track manual edits on production](#track-manual-edits-on-production) |
| Rebuild a server or its clone | [Recover a node](#recover-a-node) |
| Understand an error | [Fix a problem](#fix-a-problem) |

## Set up a node

In the admin console, go to **Settings > Git Sync**, enter the settings for the environment and save. A node is one OIE server.

### A development node, which pushes to Git

| Setting | Value |
|---|---|
| Enable Git Sync | Ticked |
| Node Role | `CONTRIBUTOR` |
| Environment Name | `dev` |
| Local Repo Path | `/opt/oie/appdata/git-sync-repo` (or leave as default) |
| Remote URL | `https://github.com/your-org/oie-channels.git` |
| Base Branch | `main` |
| Branch Pattern | `gitsync/{username}/{date}` |
| Push to remote after each commit | Ticked |
| Authentication Type | `HTTPS_TOKEN` |
| Username | Your Git username. The plugin sends no credential if this is blank |
| Password / Token | Personal access token with repository permissions |

### A production node, which receives from Git

| Setting | Value |
|---|---|
| Node Role | `RECEIVER` |
| Environment Name | `prod` |
| Push to remote after each commit | **Unticked** (production should not push back to Git) |

All other settings (remote URL, base branch, credentials) should match the development node, so that production can fetch the same repository.

After you save, refresh the panel. The status bar shows **Active** once the plugin has cloned the repository, and a log table lists recent operations. Click **Test Connection** to check that it can reach the remote.

## Commit your changes

1. Save your channels and code template libraries as usual. The status bar counts pending changes across all users.
2. Click **Commit to Git**. The dialog lists your own pending changes.
3. Enter a commit message, or leave it blank for a generated one such as `[dev] alice: 2 channels`.
4. Click **Commit**.
5. Open a pull request from the branch. If push is off, the branch is only in the local clone.

**Discard All** in the same dialog empties your pending changes. You cannot undo it, but the channels in OIE do not change. It does not remove a commit that a failed push left behind.

If another user saves the same channel or library after you, the pending change moves from your list to theirs. This matches the OIE rule that the last save wins.

The commit author is the OIE user's first name, last name and email. A user with no names appears under their username, and one with no email as `<username>@oie.local`. The plugin uses the **Commit Author** settings only if it cannot find the user.

### When commits reach the remote

With push on, a commit that succeeds is on the remote. If the push fails or the remote rejects it, you get an error, and your changes stay pending.

| Situation | What the plugin does |
|---|---|
| A push failed | Keeps the commit on the local branch. Your next commit to that branch publishes it, **even if you discarded the pending changes in between** |
| Push is off | Keeps every commit in the local clone. After you turn push on, the next commit to a branch publishes that branch only |
| Someone else pushed to the same branch | Merges the remote commits first. If they conflict, you get an error and your changes stay pending |
| Someone deleted the branch on the remote, and the remote had every commit | Starts the branch again from the base branch. The local clone keeps the old commits under `refs/oie-git-sync/deleted/` |
| Someone deleted the branch on the remote, but some commits never got there | Keeps the local branch and publishes it again |

The default branch pattern includes the date, so today's commit does not publish a branch left over from yesterday. Push that one from the clone with Git.

## Export everything

Click **Snapshot to Git** to fill a new Git repository, or to capture the current state of OIE. The base branch must already have a commit, such as one that adds a README. The export goes to `gitsync/fullsync/{date}`.

A snapshot also removes from that branch any channel, library, group or script that OIE no longer has.

## Import from Git

1. Click **Import from Git**. The plugin fetches the base branch and lists what would change.
2. Review the preview. `REMOVE` means that Git no longer has the artefact, so the import deletes it from this node.
3. Tick **Deploy channels after import** if you want the plugin to deploy them.
4. Click **Apply**. The import overwrites any local edits to the listed items.
5. Set a value for any new configuration map keys, which arrive empty.

## Exclude channels from Git

Create a `.gitsync-ignore` file in the root of the local Git repository directory, with one channel ID on each line:

```
# Channels to exclude from sync
a1b2c3d4-5678-90ab-cdef-1234567890ab
# Comments are supported
```

The plugin reads the file when it starts, so save the settings or restart OIE after an edit. The file only stops saves and snapshots from exporting a channel:

- Removing an excluded channel from OIE still records a pending delete.
- A snapshot leaves out the folder of an excluded channel, even if the base branch has one.
- An import still brings in a channel from Git, even if this node excludes it.

## Track manual edits on production

Set `driftBranchPattern`, such as `prod-drift/{date}`, to audit edits made directly on a production node. **Commit to Git** then sends changes to that branch instead of the user's feature branch. The setting is off when empty.

Set it [through the properties API](reference.md#properties-the-panel-does-not-show), because the panel does not show it. **Saving the settings panel clears it**, and production edits then go to user feature branches without warning. Set it again after each save.

The node role must be `BOTH` or `CONTRIBUTOR`, because a `RECEIVER` node records no edits. If you turn push off, the [commits stay in the local clone](../SECURITY.md#audit-commits-with-push-off).

## Recover a node

| Situation | Task | What it does |
|---|---|---|
| You wiped or rebuilt the OIE database | **Restore from Main** | Imports everything on the base branch, ignoring the last promoted commit, and overwrites artefacts with the same IDs |
| The local clone is stale or corrupt | **Reset Local Repo** | Deletes the local clone and clones it again. **It discards the pending changes of every user**, and any commit that never reached the remote |

**Reset Local Repo** also deletes `.gitsync-ignore`, unless the base branch contains it.

## Fix a problem

| What you see | Cause and fix |
|---|---|
| State is `Enabled (repo not initialised)` | The clone failed, or the existing one did not open, when the plugin started. Check the server log, remote URL and credentials, then save the settings again |
| `Base branch '...' does not exist locally or on remote` | The remote has no such branch. Create it with at least one commit, or correct **Base Branch** |
| A commit fails after several push attempts | Your changes stay pending. Fix the connection or token, then commit again, which also publishes the commit that failed. Do not use **Reset Local Repo** first, because it deletes that commit |
| `Remote did not accept` | The remote rejected the push. Look for branch protection rules on the remote, then commit again |
| `has commits that conflict with the same branch on the remote` | Merge the remote branch if you need its changes, such as through its pull request. Then delete it on the remote and commit again |
| A promotion returns 403 and the server log says it could not decrypt the API key | [Set the `apiKey` property](reference.md#properties-the-panel-does-not-show) again |
| An import reports errors | The next import tries the failed artefacts again. Fix the cause and import again |
| `No changes detected since last promotion` | Git has nothing new. This also appears when only the configuration map template changed |
| `storing credential unencrypted` in the server log | OIE had not finished starting. Save the settings again with the credential entered |
| `Failed to decrypt stored credential` in the server log | Enter the credential again in **Settings > Git Sync** |
| State is `Unknown` | The console could not read the plugin status. Check that OIE loaded the plugin |
