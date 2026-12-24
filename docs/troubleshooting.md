---
type: reference
audience: OIE administrators, channel developers and pipeline engineers, who need to find the cause of an error and fix it
---

# Troubleshooting

Find the message or state you see in the first column. The messages come from Git Sync, the plugin for the Open Integration Engine (OIE), and appear in the admin console, the server log or a promotion response.

## Setup, credentials and status

| What you see | Cause and fix |
|---|---|
| State is `Enabled (repo not initialised)` | The clone failed, or the existing one did not open, when the plugin started. Check the server log, remote URL and credentials, then save the settings again |
| `Base branch '...' does not exist locally or on remote` | The remote has no such branch. Create it with at least one commit, or correct **Base Branch** |
| `has no remote called` | Someone removed or renamed the remote in the local clone. Save the settings again, which adds it back |
| `storing credential unencrypted` in the server log | OIE had not finished starting. Save the settings again with the credential entered |
| `Failed to decrypt stored credential` in the server log | Enter the credential again in **Settings > Git Sync** |
| State is `Unknown` | The console could not read the plugin status. Check that OIE loaded the plugin |

## Commits and snapshots

| What you see | Cause and fix |
|---|---|
| A commit fails after several push attempts | Your changes stay pending. Fix the connection or token, then commit again |
| `Remote did not accept` | The remote rejected the push. Look for branch protection rules on the remote, then commit again |
| `has commits that never reached the remote, and the remote branch has changed since` | Run the `git branch -m` command from the message in the local clone, then commit again. The renamed branch keeps the old commits |
| `could not be undone` | The push failed and its commit is still on the local branch. The next commit to that branch publishes it, **even if you discard the pending changes** |
| `is damaged` | Git data is missing from the local branch. **First copy the local clone**, because commits made with push off may exist only on that branch. Then run the `git update-ref -d` command from the message, which deletes the branch, and commit again |
| `Cannot commit to the base branch` | Push is off and the branch pattern gives the base branch. Change the pattern or turn push on |
| `Cannot commit code template library` and `could not load it in full` | The message gives the reason. If it says that the server returned an older version, a database replica may lag behind, so wait and commit again. If it says `or the server could not load it`, see that row below before you save anything. Otherwise save the library again and retry, or discard your pending changes |
| `has no code on this server, or the server could not load it` | A commit or snapshot found a template without code. **Check the server log before you save the library**, because saving it while OIE cannot read a template could drop that template from it. Fix what the log shows, or restore the code of the template, then try again |
| `was saved during the commit` | Someone saved the library while the commit ran. Commit again |
| `its pending copy is missing or incomplete` | The plugin's own copy of your change is gone, and the change stays pending. Edit and save the channel or library again, or click **Discard All**, which clears all your pending changes |
| `Snapshot stopped, and nothing was committed` | The message names each artefact that the plugin could not export, with the reason. Fix those, then take the snapshot again |

## Imports and promotions

| What you see | Cause and fix |
|---|---|
| A promotion returns 403 and the server log says it could not decrypt the API key | [Set the `apiKey` property](reference.md#properties-the-panel-does-not-show) again |
| An import reports errors | The next import tries the failed artefacts again. Fix the cause and import again |
| `No changes detected since last promotion` | Git has nothing new. This also appears when only the configuration map template changed |
| `could not be read from Git` | A file in Git is missing or not valid. If it belongs to a library or channel group, the import changes nothing of that type. If it belongs to a channel, the import removes no channels but still imports the others. Correct the file in Git, then import again |
| `imported none, because` | The target refused every library or every channel group, and the message says why. If it ends with `overwrite=false`, see [the `overwrite` field](reference.md#promotion-request) |
| `belongs to more than one library` | Git has the same template in the folders of two libraries. [Remove the extra copy](upgrading.md#remove-a-template-that-is-in-two-libraries), then import again |
| `has no code in Git` | The import skips that template and leaves any copy on this server as it is. [Repair the file in Git](upgrading.md#repair-git-and-the-targets), then import again |
