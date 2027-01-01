---
type: how-to
audience: OIE administrators and channel developers, who need to set up a node, move changes to and from Git or recover a server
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
| Understand an error | [Troubleshooting](troubleshooting.md) |

## Set up a node

**First take any password out of your channels**, because the plugin sends channels to Git as they are. See [Passwords in channels](../SECURITY.md#passwords-in-channels).

In the admin console, go to **Settings > Git Sync**, enter the settings for the environment and save. A node is one OIE server.

### A development node, which pushes to Git

| Setting | Value |
|---|---|
| Enable Git Sync | Ticked |
| Node Role | `CONTRIBUTOR` |
| Environment Name | `dev` |
| Local Repo Path | `/opt/oie/appdata/git-sync-repo` (or leave as default) |
| Remote URL | `https://github.com/your-org/oie-channels.git`, without a user name or token |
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

**Discard All** in the same dialog empties your pending changes. You cannot undo it, but the channels in OIE do not change. If the plugin cannot read the list of your pending changes, **Commit to Git** shows the error and then offers **Discard All**.

If another user saves the same channel or library after you, the pending change moves from your list to theirs. This matches the OIE rule that the last save wins.

The commit author is the OIE user's first name, last name and email. A user with no names appears under their username, and one with no email as `<username>@oie.local`. The plugin uses the **Commit Author** settings only if it cannot find the user.

### When commits reach the remote

With push on, a commit that succeeds is on the remote. If the push fails or the remote rejects it, you get an error. The plugin undoes the commit and your changes stay pending, so you can commit them again or discard them.

A commit also stops, and keeps your changes pending, if the plugin has no complete copy of one. It does the same if OIE returns older code than you saved.

A commit also stops if the revision of a channel on the server is not the one in your pending changes. For example, an import may have replaced the channel after you saved it, or the plugin may have failed to record your last save. The same applies if the server has a channel or library whose deletion is pending. [Pending changes no longer match this server](troubleshooting.md#pending-changes-no-longer-match-this-server) says what to do.

With push off, every commit stays in the local clone. After you turn push on, the next commit to a branch publishes that branch only.

The default branch pattern includes the date, so today's commit does not publish a branch left over from yesterday.

### Find commits that were never pushed

The settings panel shows a warning under the status bar if the local clone has commits that it has no record of on the remote. It names each branch and its number of commits. You see the same warning when you turn push on, and it goes to the server log.

The plugin does not push these branches for you, and **not every branch on the list needs a push**. The check does not contact the remote, so it can also list:

- a branch that version 1.0.1 or earlier pushed, if someone then squash-merged it and deleted it on the remote, because those versions kept no record of the push
- a branch that someone pushed by other means since the last fetch
- every branch, after you change the remote URL and until the next fetch

Look at each branch in the local clone before you decide. These commands use `origin`, so replace it if you changed [`remoteName`](reference.md#properties-the-panel-does-not-show), and use your base branch in place of `main`:

```bash
git log -p origin/main..<branch>     # show its commits
git push origin <branch>             # if the remote still needs them
git branch -D <branch>               # if their content is already merged
```

Deleting the local branch takes it off the list. **It also deletes any commits that exist nowhere else**, so check them first. A clone without a remote gets no warning.

### How the plugin compares branches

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

Click **Snapshot to Git** to fill a new Git repository, or to capture the current state of OIE. The export goes to `gitsync/fullsync/{date}`. If the repository has no commits, the plugin first adds an empty one to the base branch.

A snapshot also removes from that branch any channel, library, group or script that OIE no longer has. If any artefact fails to export, the snapshot commits nothing and the error names each one.

## Import from Git

1. Click **Import from Git**. If the server has an API key, enter it. The plugin fetches the base branch and lists what would change.
2. Review the preview. `REMOVE` means that Git no longer has the artefact, so the import deletes it from this node. It leaves a deployed channel in place and gives a warning. `DEPLOY` means that an earlier import saved the channel, and that it only waits for deployment. Any errors and warnings appear below the list.
3. Tick **Deploy channels after import** if you want the plugin to deploy them. If any part of the import fails, it deploys none of them. Fix the errors and import again with the box ticked, which deploys them all.
4. Click **Apply**. The import uses the commit that you previewed, even if someone has merged another since. It overwrites any local edits to the listed items, except those marked `DEPLOY`. It skips any code template that has no code in Git.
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

Set it [through the properties API](reference.md#properties-the-panel-does-not-show), because the panel does not show it. Saving the settings panel does not change it.

The node role must be `BOTH` or `CONTRIBUTOR`, because a `RECEIVER` node records no edits. If you turn push off, the [commits stay in the local clone](../SECURITY.md#audit-commits-with-push-off).

## Recover a node

| Situation | Task | What it does |
|---|---|---|
| You wiped or rebuilt the OIE database | **Restore from Main** | Imports everything on the base branch, ignoring the last promoted commit, and overwrites artefacts with the same IDs |
| The local clone is stale or corrupt | **Reset Local Repo** | Clones again, then replaces the local clone. If the clone fails, nothing changes. **It discards the pending changes of every user**, and any commit that never reached the remote |

**Restore from Main cannot bring back some channel settings, because Git does not have them.** On an empty database, every channel arrives enabled and never prunes its messages. Tags are missing, and so are dependencies between channels. Leave **Deploy channels after import** clear, set these again, then deploy. A backup of the OIE database keeps them all.

**Reset Local Repo** also deletes `.gitsync-ignore`, unless the base branch contains it. It needs a remote URL, and refuses a folder that is not a clone of that remote.
