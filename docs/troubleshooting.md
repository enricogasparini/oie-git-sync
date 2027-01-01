---
type: reference
audience: OIE administrators, channel developers and pipeline engineers, who need to find the cause of an error and fix it
---

# Troubleshooting

Find the message or state you see in the first column. The messages come from Git Sync, the plugin for the Open Integration Engine (OIE), and appear in the admin console, the server log or a promotion response.

## Setup, credentials and status

| What you see | Cause and fix |
|---|---|
| State is `Enabled (repo not initialised)` | The clone failed, or the existing one did not open. Check the server log, remote URL and credentials. The next commit, snapshot, import or **Test Connection** tries again |
| State is `Cloning the repository` | The plugin is still making its first clone. Refresh the panel to see when it finishes. A commit, snapshot or import waits for it |
| `Base branch '...' does not exist locally or on remote` | The remote has no such branch. Create it with at least one commit, or correct **Base Branch** |
| `holds files but no Git repository` | **Local Repo Path** names a folder with other files in it. Set it to a new or empty folder |
| `is not a clone of the configured remote, so the plugin did not delete it` | **Reset Local Repo** found another repository in the folder. Check **Local Repo Path** and **Remote URL**. If they are correct, move the folder away. Then save the settings |
| `There is no remote URL, so the local repository is the only copy` | A reset would delete everything. Set a remote URL first |
| `Read timed out` or `connection timed out` | The Git host did not answer within [`remoteTimeoutSeconds`](reference.md#properties-the-panel-does-not-show). Check the host and the firewall, or raise the value |
| `The node role must be` | Correct `nodeRole` in the script that saves the settings |
| `has no remote called` | Someone removed or renamed the remote in the local clone. Save the settings again, which adds it back |
| `cannot read the stored Git credential` | The server cannot decrypt the credential, usually because someone restored the settings from another server or replaced the keystore. The plugin does not contact the remote until you enter the credential again in **Settings > Git Sync** and save |
| `encryption is not ready` or `could not encrypt the secret` | The plugin did not store the secret. Wait until OIE has started, or fix the encryption error in the server log, then save again |
| `The Git Sync settings were not saved` | The plugin kept the earlier settings. The rest of the message gives the reason |
| `could not be stored` | The database refused the settings, or did not return what the plugin saved. The earlier settings still apply. Check the server log and the database, then save again |
| `the database may still hold them` | The save failed, and so did putting the earlier settings back. Fix the database and save again. Then change any credential or API key that the save contained |
| `The engine held ... in clear` in the server log | The plugin has encrypted the stored value, but [change the secret](upgrading.md#change-your-secrets), because the event log may still have it |
| `Removed the stored secrets that are in clear` in the server log | The plugin could not encrypt them when it started. Enter the credential and [set the API key](reference.md#set-the-credential-and-the-api-key) again. Until then, promotions that need the key get a 403 |
| `Take the user name, token or password out of the remote URL` | Enter them in **Username** and **Password / Token** instead |
| State is `Unknown` | The console could not read the plugin status. Check that OIE loaded the plugin |

## Commits and snapshots

| What you see | Cause and fix |
|---|---|
| A commit fails after several push attempts | Your changes stay pending. Fix the connection or token, then commit again |
| `A deletion stays pending` | You deleted something that would still be in Git after a merge. The message names each branch that holds it, and what to merge or delete. Do that, then commit again |
| `Something else changed the local clone during the commit` | Another program, or a second server, uses the same folder. Give each server a folder of its own, then commit again |
| `Git already has these changes, so there was nothing to commit` | The branch already has the same content, and the plugin has cleared the pending changes |
| `Cannot lock` and `index.lock` | A server that stopped during a commit left the lock. Restart OIE, and the plugin removes it |
| `Remote did not accept` | The remote rejected the push. Look for branch protection rules on the remote, then commit again |
| `has commits that never reached the remote, and the remote branch has changed since` | Run the `git branch -m` command from the message in the local clone, then commit again. The renamed branch keeps the old commits |
| `could not be undone` | The push failed and its commit is still on the local branch. The next commit to that branch publishes it, **even if you discard the pending changes** |
| `is damaged` | Git data is missing from the local branch. **First copy the local clone**, because commits made with push off may exist only on that branch. Then run the `git update-ref -d` command from the message, which deletes the branch, and commit again |
| `has commits that it has no record of on the remote` | The local clone may have commits that were never pushed, and the message names their branches. [Check each branch](using-git-sync.md#find-commits-that-were-never-pushed), then push or delete it |
| `Git cannot hold branch` | Git cannot have both a branch `work` and a branch `work/alice`. Change **Branch Pattern**, or merge and delete the other branch if it is on the remote. If it exists only in the local clone, run the `git branch -m` command from the message there. Then commit again |
| `The remote has no commits` | Push is off and the remote repository is empty. Turn push on, or add a first commit to the base branch yourself |
| `Cannot commit to the base branch` | Push is off and the branch pattern gives the base branch. Change the pattern or turn push on |
| `Cannot commit code template library` and `could not load it in full` | The message gives the reason. If it says that the server returned an older version, a database replica may lag behind, so wait and commit again. If it says `or the server could not load it`, see that row below before you save anything. For any other reason, check the server log first, then save the library again and retry, or discard your pending changes |
| `has no code on this server, or the server could not load it` | A commit or snapshot found a template without code. **Check the server log before you save the library**, because saving it while OIE cannot read a template could drop that template from it. Fix what the log shows, or restore the code of the template, then try again |
| `was saved during the commit` | Someone saved the library while the commit ran. Commit again |
| `its pending copy is missing or incomplete` | The plugin's own copy of your change is gone, and the change stays pending. Edit and save the channel or library again, or click **Discard All**, which clears all your pending changes |
| `pending changes no longer match this server` | A channel or library on the server does not match your pending changes. [Choose which version to keep](#pending-changes-no-longer-match-this-server) |
| `could not read from the OIE database which version of each channel or library` | The plugin could not compare your pending changes with the server. Fix what the server log shows, then commit again |
| `manifest.json in the local clone, which lists the pending changes` | The plugin cannot read this user's list of pending changes, or the list is missing or empty while copies of changes are beside it. The plugin keeps the copies, but it can neither commit them nor record new saves. Restore the file from a backup. Otherwise move the folder that the message names out of the clone, or click **Commit to Git** and then **Discard All**, which deletes the copies. Then use **Snapshot to Git**, which exports what the server holds |
| `Snapshot stopped, and nothing was committed` | The message names each artefact that the plugin could not export, with the reason. Fix those, then take the snapshot again |
| `The server could not load` | OIE lists the channel, group or library with this ID but cannot read it, so a snapshot would drop it from Git. The server log says why. Correct it or delete it in OIE, or [exclude the channel](using-git-sync.md#exclude-channels-from-git), then take the snapshot again |

### Pending changes no longer match this server

The commit stops because Git would get something that the server does not hold, or lose something that it does. The message names each channel or library. Your changes stay pending.

| What the message says | Likely cause | What to do |
|---|---|---|
| `the pending copy is revision 1, but the server holds revision 2` | The plugin failed to record a save, or an import or another server that shares the database changed the channel | Check the channel in OIE. To commit the version on the server, make an edit and save it, because OIE does not record a save that changes nothing |
| `the server no longer has this channel` | An import removed the channel, or the plugin failed to record its deletion | Discard your pending changes, then take a snapshot |
| `Saving it again does not help` | Someone [excluded the channel from Git](using-git-sync.md#exclude-channels-from-git), channel sync is off, or the node role records no edits | Discard your pending changes, then take a snapshot for your other changes. A snapshot leaves out excluded channels, and every channel if channel sync is off |
| `its deletion is pending, but the server has it` | An import brought the channel or library back after you deleted it | Delete it again, or edit and save it to keep it |
| `it was saved again during the commit` | Someone saved a channel or library whose deletion was in the commit | Commit again |
| `its deletion stopped being pending` | Another commit for the same user ran at the same moment and included it, someone discarded it, or another user saved or deleted the channel or library | Refresh the panel. If you still have pending changes, commit again |

The plugin compares the revision number of a channel, not its content. It cannot tell if someone removed a channel and created it again with the same ID and revision while the plugin recorded neither, for example because someone had turned it off.

To drop the pending versions, click **Discard All**, which clears all your pending changes. Then use **Snapshot to Git**. It exports what the server holds, so your other saved changes still reach Git.

## Imports and promotions

| What you see | Cause and fix |
|---|---|
| A promotion returns 403 and the server log says it could not decrypt the API key | [Set the API key](reference.md#set-the-credential-and-the-api-key) again |
| `Invalid or missing X-GitSync-API-Key header` in the console | The key you entered is wrong, or someone set one since the panel last loaded. Refresh the panel and import again |
| `is not a full 40-character commit hash` or `is not on the base branch` | `commitHash` must name a merged commit in full. Correct the request, or leave `commitHash` out |
| An import reports errors | The next import tries the failed artefacts again. Fix the cause and import again |
| `this server's copy may have local edits` | The request had `overwrite` set to `false`, and the channel matches no version that this server [has a record of importing](reference.md#how-an-import-finds-local-edits). Copy any edit you need into Git, then send `overwrite` as `true`. Until then, imports leave this channel alone and report it each time. The other channels still import and deploy |
| `Deployment skipped` | Part of the import failed, so the server deployed no channel. Fix the errors, then run the same import again, which also deploys the channels that imported this time |
| `which the import kept as it is` | The import deployed a channel that depends on one with local edits. Check that the new version works with the kept one, or settle the edit |
| `This import left out these unfinished channels` | The request used `channelIds`, and Git has changes to other channels, or an earlier import did not finish them. After an import with `fresh`, it can also mean that Git no longer has them. Import again without `channelIds` and `fresh` to finish the channels that the message names |
| `this server does not run the saved version` | The server has the new version of these channels, but it is not deployed or did not start, or someone stopped it. Deploy the channels yourself, or import again with deployment on and without `channelIds` |
| `Deploy failed` | The import saved the channel, but it did not deploy or start. The message or the server log gives the reason. Fix it, on this server if you need to, then import again with deployment on. That import keeps your fix unless Git has a newer version |
| `A channel that it depends on may have failed` | The engine does not deploy a channel if one that it depends on fails. Fix that one, then import again with deployment on |
| `is disabled or not valid on this server` | The import saved the channel, but the engine does not deploy it. Enable it, or install the extension that it needs, then deploy it yourself |
| `they run the old code until you deploy them again` | The import changed a code template library that applies to these deployed channels. [Deploy them again](reference.md#when-a-code-template-changes) when it suits you |
| `The import undeployed these channels` | The channels ran an earlier version, and are now disabled or not valid on this server. The engine stops the earlier version before it finds that it cannot deploy the new one. Enable the channel, or install the extension that it needs, then deploy it yourself |
| `These channels differ from Git` | An earlier import saved these channels, and someone changed them on this server afterwards. The import keeps the changes. Copy any that you need into Git, because a later version from Git replaces them |
| `could not confirm that it stored what this import did` | The server did not return the record that the plugin saved. Check the server log and the database before you restart OIE, then import again |
| `shares no history with the commit to import` | The remote is now a different repository, or its history was rewritten. The import covered everything in Git and removed nothing. Delete any channel, library or group that you no longer need yourself |
| `an import with fresh removes nothing` | Git no longer has the libraries or groups that the message names. The next import without `fresh` removes them |
| `their names are not valid IDs` | Git has a folder or file that the plugin did not create. Remove it from Git |
| `has the ID of another` | Someone copied or renamed a folder or file in Git. Correct it there, then import again |
| `No changes detected since last promotion` | Git has nothing new. This also appears when only the configuration map template changed |
| `could not be read from Git` | A file in Git is missing or not valid. If it belongs to a library or channel group, the import changes nothing of that type. If it belongs to a channel, the import removes no channels but still imports the others. Correct the file in Git, then import again |
| `imported none, because` | The target refused every library or every channel group, and the message says why. If it says that the revision number differs, send [`overwrite`](reference.md#promotion-request) as `true` to replace what the target holds |
| `belongs to more than one library` | Two `library.xml` files in Git list the same template. This happens if you merged only one side of a move. Merge the other side, or take a snapshot on the server that has the template in the correct library and merge that. Then import again |
| `is not valid on this server, which may lack an extension` | The import stored the channel but did not deploy it. Check the server log for what is missing, install it and restart OIE, then deploy the channel |
| `the server already has a working copy of the channel` | The channel in Git is not valid on this server, so the import kept the working copy. Install the missing extension or correct the channel in Git, then import again |
| `is deployed, so the import did not remove it` | Someone deleted the channel in Git, but it still runs on this server. Undeploy it and delete it yourself, because later imports do not try again |
| `has no code in Git` | The import skips that template and leaves any copy on this server as it is. [Repair the file in Git](upgrading.md#repair-git-and-the-targets), then import again |
