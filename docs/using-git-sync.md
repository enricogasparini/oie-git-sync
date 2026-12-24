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
| Branch Pattern | `gitsync/{username}/{date}`. If you have several servers, see [Share a branch between servers](#share-a-branch-between-servers) |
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

1. Save your channels, code templates and libraries as usual. Saving a code template adds its whole library to your pending changes. The status bar counts pending changes across all users.
2. Click **Commit to Git**. The dialog lists your own pending changes.
3. Enter a commit message, or leave it blank for a generated one such as `[dev] alice: 2 channels`.
4. Click **Commit**.
5. Open a pull request from the branch. If push is off, the branch is only in the local clone.

**Discard All** in the same dialog empties your pending changes. You cannot undo it, but the channels in OIE do not change.

If another user saves the same channel or library after you, the pending change moves from your list to theirs. This matches the OIE rule that the last save wins.

The commit author is the OIE user's first name, last name and email. A user with no names appears under their username, and one with no email as `<username>@oie.local`. The plugin uses the **Commit Author** settings only if it cannot find the user.

### When commits reach the remote

With push on, a commit that succeeds is on the remote. If the push fails or the remote rejects it, you get an error. The plugin undoes the commit and your changes stay pending, so you can commit them again or discard them.

With push off, every commit stays in the local clone. After you turn push on, the next commit to a branch publishes that branch only.

The default branch pattern includes the date, so today's commit does not publish a branch left over from yesterday. Push that one from the clone with Git.

The plugin never merges. With push on, it compares the local branch with the remote before each commit:

| Local branch | What the plugin does |
|---|---|
| The remote has, or once had, every local commit | Starts from the remote branch, or from the base branch if someone deleted the remote one. Commits that someone removed from the remote do not come back |
| Has extra commits, and the remote has nothing else new | Adds your commit and pushes them all |
| Has extra commits, and someone changed or deleted the remote branch since | Stops with an error that gives a `git branch -m` command. Your changes stay pending |

### Share a branch between servers

**If two servers change the same channel or code template library on one branch, the later commit replaces the whole of the earlier version.** The plugin does not combine the two or warn you. The earlier version stays in the branch history, but the pull request shows only the final result.

Servers share a branch when the pattern gives both the same name, such as when one user commits from two servers on the same day. To keep them apart, give each server its own Environment Name and add `{environment}` to **Branch Pattern**. The same applies to `driftBranchPattern`.

Snapshots ignore the pattern. Every server that takes one on the same day uses the same `gitsync/fullsync/{date}` branch. The later snapshot replaces all of the earlier one, including channels that only the first server has.

## Export everything

Click **Snapshot to Git** to fill a new Git repository, or to capture the current state of OIE. The base branch must already have a commit, such as one that adds a README. The export goes to `gitsync/fullsync/{date}`.

A snapshot also removes from that branch any channel, library, group or script that OIE no longer has. It stops, and exports nothing, if the server cannot load its code templates or holds one without code.

## Import from Git

1. Click **Import from Git**. The plugin fetches the base branch and lists what would change.
2. Review the preview. `REMOVE` means that Git no longer has the artefact, so the import deletes it from this node.
3. Tick **Deploy channels after import** if you want the plugin to deploy them.
4. Click **Apply**. The import overwrites any local edits to the listed items. The import skips any code template that has no code in Git, and warns you in the result but not in the preview.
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
| A commit fails after several push attempts | Your changes stay pending. Fix the connection or token, then commit again |
| `Remote did not accept` | The remote rejected the push. Look for branch protection rules on the remote, then commit again |
| `has commits that never reached the remote, and the remote branch has changed since` | Run the `git branch -m` command from the message in the local clone, then commit again. The renamed branch keeps the old commits |
| `could not be undone` | The push failed and its commit is still on the local branch. The next commit to that branch publishes it, **even if you discard the pending changes** |
| `is damaged` | Git data is missing from the local branch. **First copy the local clone**, because commits made with push off may exist only on that branch. Then run the `git update-ref -d` command from the message, which deletes the branch, and commit again |
| `Cannot commit code template library` | The pending copy lacks template code, and the plugin could not load it from OIE. Save the library again and retry, or discard your pending changes |
| `was saved during the commit` | Someone saved the library while the commit ran. Commit again |
| `has no code on this server` | OIE holds a template with an ID but no code, so the snapshot or commit stops. Restore the code of that template on this server, then try again |
| `has no code in Git` | The import skipped that template and left any copy on this server as it is. [Repair the file in Git](upgrading.md#repair-git-and-the-targets), then import again |
| `Cannot commit to the base branch` | Push is off and the branch pattern gives the base branch. Change the pattern or turn push on |
| `has no remote called` | Someone removed or renamed the remote in the local clone. Save the settings again, which adds it back |
| A promotion returns 403 and the server log says it could not decrypt the API key | [Set the `apiKey` property](reference.md#properties-the-panel-does-not-show) again |
| An import reports errors | The next import tries the failed artefacts again. Fix the cause and import again |
| `No changes detected since last promotion` | Git has nothing new. This also appears when only the configuration map template changed |
| `storing credential unencrypted` in the server log | OIE had not finished starting. Save the settings again with the credential entered |
| `Failed to decrypt stored credential` in the server log | Enter the credential again in **Settings > Git Sync** |
| State is `Unknown` | The console could not read the plugin status. Check that OIE loaded the plugin |
