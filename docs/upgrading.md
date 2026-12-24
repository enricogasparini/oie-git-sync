---
type: how-to
audience: OIE administrators upgrading the plugin from version 1.0.1 or earlier, who need to change their secrets and repair code templates in Git
---

# Upgrade from version 1.0.1 or earlier

Versions up to 1.0.1 of the plugin for the Open Integration Engine (OIE) had two faults that an upgrade alone does not put right:

- They let the engine record the Git password or token and the API key **in clear**. Upgrade every server, then [change these secrets](#change-your-secrets).
- They could commit the templates of a code template library to Git **without their code**. Importing such a file then removed the code from the target server. [Check your files in Git](#check-your-files-in-git) before you import anything.

## Upgrade the plugin

1. Install the new version on each OIE server, as in [Installation](../README.md#installation).
2. Do not import on any server until you have checked Git. The new version skips a template without code, but an older one removes the code from the target.

3. If a script changes the settings or promotes, check it against [the new rules](#check-your-scripts).

You can keep your pending changes. The new version loads each pending library from OIE again before it commits, and refuses the commit if any code is missing. It also refuses a channel that [no longer matches the server](troubleshooting.md#pending-changes-no-longer-match-this-server).

An earlier version that failed to record a save, for example on a full disk, can have left a copy that its list of changes does not name. The new version then neither commits nor records that user's changes until you clear it, as the [troubleshooting guide](troubleshooting.md) explains under `manifest.json in the local clone`.

## Change your secrets

Do this after the upgrade, for each server that has ever had a Git password, token or API key saved:

1. Create a new token or password at your Git host, and revoke the old one.
2. In **Settings > Git Sync**, enter the new one and save.
3. If the server uses an API key, [set a new one](reference.md#set-the-credential-and-the-api-key), and update every pipeline that sends it.
4. If a remote URL has ever contained a token, treat that token in the same way.

The new version encrypts any of these that it finds stored in clear when it starts. It also moves a token out of the remote URL. **It cannot clean up older records**, so these may still hold the old values:

| Record | What to do |
|---|---|
| The engine's event log, as `Set plugin properties` events | Delete the events or restrict who can read them, following your retention rules |
| Exports of the event log, and copies sent to a monitoring system | The same |
| Database backups, and backups of the server configuration | Restrict access, and let them expire. If you restore one, restart OIE so that the plugin encrypts what it holds |
| The server log, if the remote URL contained a token | The same |

Once you revoke the old values, those copies no longer give access.

## Check your channels for passwords

Earlier documents said that OIE encrypts the passwords in channels. **It does not**, so a password typed into a connector is in Git in clear. Change each such password, then [move it to the configuration map](../SECURITY.md#passwords-in-channels).

## Check your scripts

| Before | Now |
|---|---|
| A property that a save left out returned to its default | It keeps its value. Send it empty to clear it |
| An empty `credentialPassword` kept the stored credential | It clears the credential. Leave the property out to keep it |
| Saving the panel removed the API key | The key stays, so console imports now ask for it |
| `commitHash` in a promotion could be a branch name, a short hash or an unmerged commit | It must be the full hash of a commit on the base branch |
| An unknown `nodeRole` counted as `BOTH` | The plugin refuses the save |
| A script could set a secret with the other properties | It still can, but the event log records the value. Use [the separate operations](reference.md#set-the-credential-and-the-api-key) |

If you use an access-control extension, the plugin now registers the Promote permission. Give it to the accounts that promote, and check that they can still do so.

## Check your files in Git

Only **Commit to Git** left code out. Files that **Snapshot to Git** wrote are complete.

Run this in a clone of the channel repository, with your base branch in place of `main`:

```bash
git fetch origin
git grep -L '<properties' origin/main -- 'code-templates/*/*.xml' ':!code-templates/*/library.xml'
```

The command lists each template file that has no code. If it lists nothing, the branch is not affected and you can stop here.

An affected file holds only an ID:

```xml
<codeTemplate version="4.5.2">
  <id>a1b2c3d4-5678-90ab-cdef-1234567890ab</id>
</codeTemplate>
```

A complete file also has a `<name>` and a `<properties>` element. That includes a template whose code is deliberately empty.

## Repair Git and the targets

1. Choose the server that still holds the correct code, usually the development server. Open an affected template there and check that you can see its code.
2. On that server, click **Snapshot to Git**. If it stops with an error, [fix what the message names](troubleshooting.md#commits-and-snapshots) and take it again.
3. Open a pull request from the `gitsync/fullsync/{date}` branch. Review all of it, because a snapshot includes every difference between that server and the base branch.
4. Merge the pull request, then run the check above again. It should list nothing.
5. On each target that imported an affected file, [import from Git](using-git-sync.md#import-from-git) or [promote from your pipeline](promotion.md).
6. Open the same templates on each target and check that the code is back.

## Files left behind by earlier versions

Versions up to 1.0.1 left the old file in Git when someone moved a template to another library or deleted it. The new version ignores a template file that `library.xml` does not list, so these files do no harm. A snapshot removes them, because it replaces the folder of every library.

## Go back to version 1.0.1

Go back only if you must, because version 1.0.1 has the faults that this guide starts with. It can read the settings, the encrypted secrets and the local clone of the new version.

1. Commit or discard all pending changes, then install version 1.0.1 and restart OIE.
2. If you change anything in the settings panel, do it now. Each save there clears the API key and every other setting that the panel does not show.
3. After the last save in the panel, set the API key again through the extension properties API. Check that a promotion without the key gets a 403.
4. Do not commit code template libraries from version 1.0.1. Use **Snapshot to Git** instead.

When you upgrade again, [change your secrets](#change-your-secrets) once more.
