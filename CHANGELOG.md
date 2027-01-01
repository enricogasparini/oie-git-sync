---
type: reference
audience: Anyone upgrading the plugin, checking what changed before they do
---

# Changelog

This file records all changes of note to this project.

It follows the [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) format,
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- The settings panel and the `/status` endpoint now report commits in the local
  clone that never reached the remote, with the name and commit count of each
  branch. Turning push on also shows the warning and writes it to the server log.
- `remoteTimeoutSeconds` limits how long the plugin waits for a silent Git host.
  The default is 30 seconds.
- The settings panel can remove the stored Git credential.
- `/credential` and `/apiKey` set the two secrets, and `/credential/_clear` and
  `/apiKey/_clear` remove them.

### Security
- **Change your Git credential and API key after you upgrade.** Earlier versions
  let the engine record them in clear in its event log. The [upgrade
  guide](docs/upgrading.md#change-your-secrets) says which records may hold them.
- The panel now sends the Git credential through an operation of its own, which
  the engine records without the value. The API key has one too.
- When the plugin starts, it encrypts any credential or API key that it
  finds in clear, and moves a token out of the remote URL.
- The plugin never stores a secret that it cannot encrypt. It refuses the save.
- If a settings save fails for any reason, the plugin puts the earlier settings
  back, and keeps running with them.
- If the server cannot decrypt the stored Git credential, the plugin no longer
  contacts the remote. Before, it tried to sign in with an empty password.
- The plugin now registers the Promote permission with the engine. Stock OIE does
  not enforce permissions, so this matters only with an extension that does.
- The plugin no longer checks out symbolic links from the repository. Links that
  you made in the clone yourself stay.
- A promotion refuses a `commitHash` unless it is the full hash of a commit on
  the base branch.
- The promotion endpoints now refuse requests if the server cannot decrypt the
  configured API key.
- The security policy said that OIE encrypts the passwords in channels. It does
  not. [Passwords in channels](SECURITY.md#passwords-in-channels) says what to do.

### Changed
- A settings save now keeps every property that it leaves out, including the API
  key and the drift branch pattern. It clears one that is present but empty,
  including `credentialPassword`.
- **Import from Git** and **Restore from Main** ask for the API key if the server
  has one.
- A commit or discard for another user now records who asked for it.
- **Import from Git** applies the commit that you previewed.
- **Reset Local Repo** clones first and replaces the old clone afterwards, so a
  failure changes nothing. It refuses to run without a remote URL, or on a folder
  that is not a clone of that remote. The panel names the commits it would lose.
- The first clone runs in the background, so OIE starts and deploys its
  channels without waiting for the Git host. `/status` and the panel say that
  the clone is running.
- If a clone failed, the next commit, snapshot, import or connection test tries
  again. Before, only a save of the settings or a restart did.
- A deletion stays pending, with an error, while another unmerged branch still
  has the channel or library, or if merging your branch would leave it on the
  base branch. The error says what to merge or delete.
- The plugin refuses to save a node role that does not exist.
- Commits name the configured commit author as the committer. Before, they
  named the service account and host of the server.
- An import with `overwrite` set to false now keeps a channel that may have local
  edits, and reports an error so that a later import tries again. Before, it
  replaced or removed the channel. The default is still true.
- The response of an import now lists those channels in `keptChannelIds`. They do
  not stop the import of the other channels, or their deployment. A warning names
  any deployed channel that depends on a kept one.
- Saving the settings, in the panel or through the API, no longer changes
  `lastPromotedCommit` or the list of what imports left unfinished. If the
  repository changes to one with another history, the next import covers
  everything in it, removes nothing and gives a warning.
- An import with `channelIds` now remembers the changed channels that it left out,
  and names them in a warning. Before, later imports skipped those changes.
- An import with `fresh`, such as **Restore from Main**, now names what Git deleted
  since the last import, and the next import without `fresh` removes it. Before,
  later imports skipped those deletions.
- An import that changes a code template library now names the deployed channels
  that still run the old code. It does not deploy them again.
- An import now warns if it keeps a channel that differs from Git, if it skips a
  file whose name is not a valid ID, and if a disabled channel no longer runs
  because of it. It also warns if the server did not store the import's record.
- An import in which anything fails now deploys no channel, and a warning says so.
  Before, it deployed the channels that had imported. To deploy them, fix the
  errors and run the same import again.
- An import with `deploy` set to true now asks the engine whether each channel
  runs the version that it saved, and reports an error for any that does not. That
  includes a channel that did not start, and one that the engine left out because
  a channel it depends on failed. Before, it reported success.
- A later import with `deploy` set to true deploys those channels again. It does
  not import them again unless Git has changed them, so it keeps a fix that
  someone made on the target.
- An import no longer counts a disabled channel as deployed, and adds a warning
  that names it.
- A snapshot stops with an error that names each artefact it could not export,
  and commits nothing. Before, it left the artefact out, so the next import
  deleted it from the target.
- A snapshot also stops if OIE lists a channel, channel group or library that it
  cannot load. The error gives the ID.
- A commit stops, and keeps the pending change, if the pending copy of a channel
  is missing or incomplete. Before, the plugin cleared the change. Save the
  channel again, or discard your pending changes.
- An import with `overwrite` set to false now fails if the target has a different
  revision of a changed library, template or channel group. Before, it reported
  success without importing them.
- A promotion request that leaves out `overwrite` now gets the documented default,
  true. Before, the server read it as false.
- An import stores a channel that is not valid on the target, usually because the
  target lacks an extension, but gives a warning and does not deploy it. It
  refuses to replace a working copy with one.
- An import fails if it cannot merge the configuration map. Before, it only gave
  a warning.
- The plugin refuses to commit to the base branch if push is off and the clone
  has a remote, because it would lose the commit.
- An import stops with an error if the configured base branch does not exist.

### Fixed
- **A failed save or an import no longer makes a commit put an older channel in
  Git.** Before, if the plugin failed to record a save, for example because the
  disk was full, the next commit used the copy of an earlier save and reported
  success. A commit now stops, and keeps your changes pending, if the revision of a
  channel on the server is not the one in your pending changes. It checks before it
  starts, and again as it copies the changes into the clone. The error names each
  channel and says what to do.
- A commit also stops if the server no longer has a channel with a pending edit,
  or if it has a channel or library whose deletion is pending.
- A commit now takes the code of a library as the server holds it when the commit
  copies it. Before, it could miss a change made while it waited for Git.
- If the plugin cannot read a user's list of pending changes, or the list is
  missing or empty beside copies of changes, it now refuses that user's commits
  and keeps the copies. Before, the next commit deleted them. **Commit to Git**
  shows the error, then offers **Discard All**.
- If two commits for the same user run at the same moment, the second no longer
  says that someone saved a deleted channel or library again.
- A status request that waits while a clone starts now answers without waiting for
  the clone.
- A commit now checks that it is on the branch that reached the remote. Before,
  a tag with the same name, or another program in the clone, could leave the
  commit off the branch, and the plugin still cleared the pending changes.
- A commit or snapshot that fails part-way no longer leaves files in the clone,
  where they blocked later commits and an import could read them.
- A commit or snapshot now works in a repository that has no commits. The plugin
  first adds an empty commit to the base branch.
- If a branch such as `work/alice` stops Git from creating `work`, the error now
  names both branches and says what to do.
- A first clone now works after an earlier attempt failed and someone saved a
  channel.
- After a server stopped during a commit, the plugin removes the lock that Git
  left behind.
- If saving a pending change fails, the other user who had the same channel or
  library pending keeps their copy.
- A commit with nothing to commit says so. Before, the panel showed an older
  commit.
- **Committed code template libraries now include the code.** Before, a commit of
  a library wrote only the ID of each template, without its name or code.
  Importing such a file removed the code from the target server. Snapshots were
  not affected. If anyone has committed a library with an earlier version, take
  a full snapshot after you upgrade, on the server that holds the correct code,
  and merge it into the base branch. The [upgrade guide](docs/upgrading.md) says
  how to check your files and repair them.
- An edit to the code of a template now becomes a pending change of its library.
  Before, the plugin missed it unless the library changed too.
- If the plugin cannot load the code of a template, it reports the failure and
  keeps the earlier pending copy. It refuses to commit a library with code
  missing, and first reloads any pending copy that an earlier version left
  without code.
- Before a commit, the plugin loads every pending library from the engine again,
  and stops if the engine returns an older version than the one saved. This can
  happen with a read-only database replica that lags behind.
- An import no longer deletes a template that moved to another library.
- An import now refuses a channel or code template file that holds the ID of
  another one. Before, it could replace that other channel or template.
- A snapshot now keeps the whole of a channel whose extension the server lacks.
  Before, it wrote the channel without its scripts and connector settings, and
  the next import could overwrite a good copy.
- An import ignores a template file that the library does not list. Version 1.0.1
  left such files behind when someone moved or deleted a template.
- An import no longer records a deployed channel as removed. The engine keeps such
  a channel, so the import gives a warning that names it.
- An import that the engine refuses, in full or in part, now fails, so the next
  import tries it again. Before, the plugin reported success and skipped the
  change from then on.
- If the plugin cannot read a library or channel group in Git, it imports and
  removes none of that type. If it cannot read a channel, it removes no channels.
  A folder with a file missing no longer counts as deleted.
- The plugin now remembers each artefact that an import did not finish, including
  a channel that it saved but did not deploy. Later imports try it again, even if
  an import of other channels succeeds in between or Git goes back to an older
  version. A warning names any channel still waiting.
- An import no longer drops a template from its library if the target cannot read
  that template.
- The import preview in the console now shows errors and warnings.
- An import skips a template file that has no code, shows a warning, and leaves
  the template on the target as it is.
- If a push fails, or the remote rejects it, the plugin now reports the failure,
  undoes its local commit and keeps the pending changes. The next attempt
  commits them again on top of the latest remote branch.
- Commits made with push turned off now stay on their local branch, and go to
  the remote with the next commit to that branch after push is on. If the remote
  branch has changed in the meantime, the plugin stops and explains how to
  recover. It never merges.
- If someone rewrites, recreates or deletes a branch on the remote, the plugin
  no longer publishes the commits that they removed.
- A branch that gets no commit, because the push failed or nothing changed, no
  longer stays behind. It could publish old history from the base branch or from
  a remote that you have since replaced.
- Committing a code template library or channel now replaces its whole folder in
  Git, so a template deleted from the library goes from Git too.
- In a clone with no remote, an import pinned to an older commit no longer drops
  later commits from the base branch.
- If the plugin stops while changing the remote URL, it finishes the change at
  the next start.
- An import after a failed push no longer moves the feature branch.
- A channel or library saved again during a commit stays pending.
- A new clone now uses the configured `remoteName`. Before, the first commits
  with a name other than `origin` did not reach the remote.
- A `pushRetryCount` of 0 now means one attempt, not an error.
- A damaged local branch now gives an error that names the branch, says how to
  recover, and warns that commits made with push off may exist only there.

## [1.0.1] - 2026-06-12

### Security
- **Log injection hardening (CodeQL).** A new `LogSanitiser.clean()` helper
  processes REST-supplied values (usernames, branch names, commit messages,
  author identity). It strips line terminators before the plugin
  puts a value into a log message, so a crafted value cannot forge extra log
  lines.

### Fixed
- Malformed numeric plugin properties (`pushRetryCount`, `pushRetryDelayMs`)
  no longer throw `NumberFormatException` during configuration updates. They
  fall back to the documented defaults with a warning.
- Added missing `@Override` annotations on the settings panel's `SwingWorker`
  implementations and removed an unused `runImport` parameter (CodeQL notes).

## [1.0.0] - 2026-06-12

Initial public release.

### Added
- Server extension skeleton with implementations of `ServicePlugin`, `ChannelPlugin`, and
  `CodeTemplateServerPlugin`.
- **Direction A (OIE → Git), batch commit flow.**
  - `PendingChangeTracker` records per-user pending changes to
    `.gitsync-pending/{username}/` with atomic manifest writes.
  - "Commit to Git" dialog flushes the user's pending changes as a single
    commit on a per-user feature branch (default pattern
    `gitsync/{username}/{date}`; tokens `{username} {date} {environment} {branch}`).
  - Cross-user reconciliation: edits to the same entity by a later user
    remove it from earlier users' pending sets (matches OIE last-save-wins).
  - "Snapshot to Git" exports a full mirror of the current OIE state
    (including deletions since the previous snapshot) to a
    `gitsync/fullsync/{date}` branch.
  - Commit author resolved from the OIE user's first name, last name, and
    email via `UserController`.
- **Direction B (Git → OIE), pipeline-driven promotion.**
  - `POST /api/extensions/gitsync/promote` imports changes from Git.
  - Incremental diff against `lastPromotedCommit`; or `fresh=true` recovery
    mode that re-imports everything from the target commit.
  - Imports **all artefact types**, not just channels:
    - Channels via `ChannelController.updateChannel`, preserving the
      target's channel metadata (enabled state, pruning settings) and tags.
    - Code template libraries via `CodeTemplateController.updateLibrariesAndTemplates`,
      merged with the target's unchanged libraries so a partial promotion
      never deletes them.
    - Channel groups via `ChannelController.updateChannelGroups`, merged the
      same way.
    - Global scripts via `ScriptController.setGlobalScripts` (a script file
      deleted in Git blanks the corresponding script on the target).
    - Configuration map via merge: new keys added with empty values and the
      template's comments, and existing values never overwritten.
  - Pinned promotion: `commitHash` in the request resets the working tree to
    that commit so the imported content matches the pin exactly; an
    unresolvable pin stops the promotion with an error.
  - The fetch/detect/apply phases run under the repository lock so a
    concurrent "Commit to Git" cannot leak feature-branch content into a
    promotion.
  - `lastPromotedCommit` only advances when every artefact imported cleanly,
    so the next promotion retries failed artefacts.
  - With `overwrite=false`, the result reports channels skipped because of
    local modifications on the target as errors, and leaves them out of deploy.
  - Preview-then-apply UX in the admin console with a "Deploy after import"
    checkbox.
  - `SyncGuard` thread-local suppression prevents circular commits during
    promotion.
  - `PERMISSION_PROMOTE` RBAC permission.
- **API key authentication for promotion endpoint.** New `apiKey`
  plugin property (encrypted at rest via `CredentialStore`). When set,
  the servlet validates the `X-GitSync-API-Key` header on `promote()`
  and `previewPromotion()` calls using a constant-time comparison,
  returning 403 on mismatch. Empty means no check. Defence-in-depth for
  CI/CD pipelines.
- **Prod drift detection.** New `driftBranchPattern` plugin property.
  When set, `commitPending()` routes changes to a drift branch (e.g.
  `prod-drift/{date}`) instead of the user's feature branch. Uses the
  same token system as the commit branch pattern. Empty means disabled.
- **Node roles.** `CONTRIBUTOR` / `RECEIVER` / `BOTH` (default `BOTH`). The
  settings panel filters task buttons based on the selected role.
- **Recovery.** `Reset Local Repo` nukes and re-clones the local working
  tree; `Restore from Main` re-imports everything from the trunk branch.
- **Git repository layout** under the repo root:
  - `channels/{channel-id}/channel.xml` + `channel-metadata.json`
  - `code-templates/{library-id}/library.xml` + `{template-id}.xml`
  - `global-scripts/{deploy,undeploy,preprocessor,postprocessor}.js`
  - `channel-groups/{group-id}.xml`
  - `config-map/config-map-template.json` (keys and comments only)
  - `.gitsync-ignore` (channel IDs to exclude)
- **Swing settings panel** with status bar, sync log table, Test Connection,
  Snapshot to Git, Commit to Git, Import from Git, Restore from Main, Reset
  Local Repo.
- **XStream alias registration.** `ObjectXMLSerializer.processAnnotations()`
  in `init()` for all 6 model DTOs so REST XML uses short element names
  instead of fully-qualified class names.
- **Test suite, coverage gate and formatter.** 250+ unit and integration
  tests across the server module covering `FileUtils`, `CredentialStore`,
  `ArtifactSerializer`, `PendingChangeTracker`, `GitRepoManager`
  (JGit-backed lifecycle, recovery, deletion staging, pinned reset, and a
  16-thread setter/commit contention test), `PromotionService` merge
  helpers, `GitSyncPlugin` lifecycle and save-hook guards,
  `NodeRole`/`CredentialType`/`GitSyncProperties`, model DTOs, and an
  annotation contract test for `GitSyncServletInterface`. Ant targets
  `test`, `coverage`, `coverage-enforce`, `format`, and `format-check`.
  JaCoCo enforces 80% line / 70% branch on the in-scope set. google-java-format
  runs as a CI gate. Mockito uses the inline mock maker via the SPI
  resource so `final` methods and `mockStatic` work without surprises.
- **Distribution** as a single `gitsync-<version>.zip` containing
  `gitsync-server.jar`, `gitsync-shared.jar`, `gitsync-client.jar`, and
  runtime dependencies (JGit, JSch, SLF4J API).

### Fixed
- **Pre-release review fixes (Direction B / promotion):**
  - Promoting a subset of channel groups or code template libraries no
    longer deletes the unchanged ones on the target: the engine's update
    methods treat the passed collection as the complete set, so the plugin now
    merges the changed artefacts with the existing ones first.
  - Promotion now actually imports code template bodies: it passes them in the
    `updatedCodeTemplates` parameter, which is the only place the engine
    persists template content from. Promotion removes templates deleted in Git
    on the target.
  - Promotion no longer re-enables disabled channels, resets pruning
    settings, or strips channel tags. It copies the target's existing metadata
    onto the imported channel before `updateChannel`.
  - The plugin persists `lastPromotedCommit` only when the promotion succeeded
    in full. Previously a partial failure advanced it, and no later promotion
    retried the failed artefacts or said so.
  - Promotion reads the working tree under the repository lock, closing a
    race where an in-flight "Commit to Git" could check out a feature branch
    mid-promotion and import unreviewed content.
  - A `PromotionRequest.commitHash` pin now imports the file content of
    that commit (previously the pin applied to the diff, but the content came
    from HEAD).
  - Promotion checks the return value of `updateChannel`. It records skipped
    channels (`overwrite=false` against a locally modified target) as errors
    and leaves them out of deployment. Previously it reported them as promoted
    and redeployed them with the old configuration.
- **Pre-release review fixes (Direction A / commit flow):**
  - A channel save landing while "Commit to Git" is in flight is no longer
    silently wiped: the post-commit clear removes only the snapshot of
    changes in the commit.
  - A failed commit (push exhaustion, I/O error mid-flight) no longer
    wedges every subsequent commit, because the base-branch checkout discards the
    stranded dirty working tree first.
  - Channel/library deletions are always recorded as pending DELETEs;
    checking the base-branch working tree missed artefacts committed to a
    not-yet-merged feature branch, and Git resurrected them after merge.
  - "Snapshot to Git" now mirrors deletions: it clears and
    re-serialises each synced directory, and stages the resulting deletions
    (the JGit `AddCommand` does not stage deletions on its own).
- **`SyncGuard.runSuppressed` no longer drops outer suppression on
  nested unwind.** A nested call previously cleared the thread-local
  on exit even when suppression applied to the outer scope, briefly
  re-enabling Direction A commits inside Direction B promotion. Both
  paths run on the same Jetty thread so the bug was real but quiet;
  surfaced by the unit tests, fixed in the same commit.

### Security
- **Credentials encrypted at rest.** The plugin encrypts the Git credential
  password/token via OIE's `Encryptor` before persisting it to plugin
  properties. Save is idempotent: re-saving the form without editing the
  password field does not touch the stored value.
- **No credential round-trip to the client.** The admin console's password
  field is never populated from stored properties; a tooltip explains that
  leaving the field blank preserves the existing value.
- **Remote URL sanitisation.** The plugin strips credentials from HTTPS URLs with
  embedded userinfo (`user:token@`) before writing them to log messages.
- **Path traversal hardening.** The plugin neutralises usernames consisting only of
  dots (`.`, `..`) before using them as pending-directory names (a
  username of `..` previously made `POST /pending/discard` resolve to the
  repo root and recursively delete the local clone), and verifies
  that the resolved directory sits inside `.gitsync-pending/`. Artefact IDs are
  validated against path separators and dot-only segments at every site
  where they become directory names (save hooks, pending-change commits,
  and promotion change detection).
- **Constant-time API key comparison.** The `X-GitSync-API-Key` check uses
  `MessageDigest.isEqual` so response timing cannot leak how much of a
  guessed key matched.
