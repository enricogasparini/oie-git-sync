---
type: how-to
audience: Pipeline engineers, adding a step that imports approved OIE changes from Git after a merge
---

# Promote from a pipeline

After a pull request merges, a pipeline can tell the target Open Integration Engine (OIE) server to import the change. It does this with one HTTPS call to the plugin's promotion endpoint.

The target fetches the base branch and imports what changed since its last promotion. The first promotion imports everything.

The call can also deploy the channels, which starts them with the new configuration. The [reference](reference.md#promotion-request) lists every request and response field.

**A promotion also deletes.** It removes any channel, library or group that someone deleted in Git since the last promotion, and a pipeline gets no confirmation prompt. The [preview](#preview-the-change) shows these as `REMOVE` records.

The target keeps any deployed channel, and the result has a warning that names it. Undeploy and delete it yourself, because later promotions do not try again.

If the target cannot read a changed channel, library or group from Git, it removes nothing of that type and reports an error.

## Before you start

- Set up the target with the same remote URL, base branch and credentials as the source, as in [Set up a node](using-git-sync.md#set-up-a-node).
- Create an OIE user for the pipeline. See [Permissions](reference.md#permissions) for what limits that user.
- Decide whether to set an [API key](reference.md#set-the-credential-and-the-api-key) on the target as a second check. Callers must then send the key as well as the login, and the console asks for it before an import.

## Preview the change

A preview reports what would change and imports nothing:

```bash
curl -X POST https://prod-oie:8443/api/extensions/gitsync/promote/preview \
  -u cicd-user:password \
  -H "X-Requested-With: XMLHttpRequest" \
  -H "Content-Type: application/xml" \
  -d '<promotionRequest>
    <overwrite>true</overwrite>
  </promotionRequest>'
```

**Check `<errors>` as well as the records**, because a preview can also return `<success>false</success>`. It reports each changed file that the target cannot read from Git.

The `<warnings>` element can name these problems, and neither makes a promotion fail:

- **A code template that has no code in Git.** The promotion skips it and leaves any copy on the target as it is. Before you promote again, [repair the files in Git](upgrading.md#repair-git-and-the-targets).
- **A channel that is not valid on the target**, usually because the target lacks an extension. The promotion stores the channel but does not deploy it. If the target already has a working copy, this is an error instead.

## Promote

Check what `overwrite` and `deploy` do before you send the request:

- **`overwrite` is `true` if you leave it out.** With `false`, the import keeps any channel that may have local edits and reports an error for it. The [reference](reference.md#how-an-import-finds-local-edits) says how it decides. It also fails for any changed library, code template or channel group whose revision number differs on the target, even if nobody edited it there.
- **`deploy` set to `true` needs an import without failures.** If any part of the import fails, the target deploys no channel and a warning says so. The channels that imported stay on the target, so [fix the errors and send the same request again](#check-the-result) to deploy them all. Warnings do not stop deployment, and neither does a channel that the import keeps for its local edits.

**The import never deploys a channel that it keeps for its local edits.** The other channels still import and deploy. Every later import with `overwrite` set to `false` reports the same error, and returns `<success>false</success>`, until you settle the edit in one of these ways:

- Commit the edit to Git and merge it, then promote again.
- Replace it by sending `overwrite` as `true`. To replace that channel only, put its ID in [`channelIds`](reference.md#promotion-request), and set `deploy` to `true` to deploy it too. The filter does not cover libraries and groups, so this call also overwrites changed ones.

This call imports the changes and deploys the channels:

```bash
curl -X POST https://prod-oie:8443/api/extensions/gitsync/promote \
  -u cicd-user:password \
  -H "X-Requested-With: XMLHttpRequest" \
  -H "Content-Type: application/xml" \
  -d '<promotionRequest>
    <deploy>true</deploy>
    <overwrite>true</overwrite>
  </promotionRequest>'
```

If the target node has the `apiKey` setting, also pass the shared secret: `-H "X-GitSync-API-Key: $GITSYNC_API_KEY"`. The endpoint returns 403 if the key does not match, or if the target cannot decrypt its stored key. For the second case, set the key again on the target.

The endpoint also accepts the fully qualified element name, `<com.mirth.connect.plugins.gitsync.model.PromotionRequest>`.

## Check the result

Look for `<success>true</success>` in the response, because a promotion that reports errors can still return HTTP 200. Both examples below do this.

`<success>false</success>` can also mean only that the import kept channels with local edits. In that case the response has as many errors as entries in `<keptChannelIds>`, and nothing else went wrong. If you use `overwrite` set to `false` in a pipeline, compare the two to tell a kept edit from a failure.

After any other error, fix the cause with the help of [Troubleshooting](troubleshooting.md#imports-and-promotions), then promote again. The target remembers what the import did not finish, so the next run retries it. That includes channels that it saved but that do not run yet.

You can fix such a channel on the target. The next run keeps your fix, unless Git has a newer version of the channel.

A promotion with `channelIds` leaves the other changed and unfinished channels waiting, and a warning names them. They wait until you promote without `channelIds`.

If the promotion changed a code template library, a warning can name deployed channels that still run the old code. [Deploy those channels again](reference.md#when-a-code-template-changes) when it suits you, because the promotion does not.

## Example: GitHub Actions

```yaml
name: Promote to Prod

on:
  push:
    branches: [main]

jobs:
  promote:
    runs-on: ubuntu-latest
    steps:
      - name: Promote channels to Prod
        run: |
          RESULT=$(curl -sf -X POST https://prod-oie.example.com:8443/api/extensions/gitsync/promote \
            -u "${{ secrets.OIE_PROD_USER }}:${{ secrets.OIE_PROD_PASSWORD }}" \
            -H "X-Requested-With: XMLHttpRequest" \
            -H "X-GitSync-API-Key: ${{ secrets.GITSYNC_API_KEY }}" \
            -H "Content-Type: application/xml" \
            -d '<promotionRequest>
              <deploy>true</deploy>
              <overwrite>true</overwrite>
            </promotionRequest>')
          echo "$RESULT"
          echo "$RESULT" | grep -q "<success>true</success>" || exit 1
```

## Example: Azure DevOps

```yaml
trigger:
  branches:
    include:
      - main

pool:
  vmImage: 'ubuntu-latest'

steps:
  - task: Bash@3
    displayName: 'Promote channels to Prod'
    inputs:
      targetType: 'inline'
      script: |
        RESULT=$(curl -sf -X POST https://prod-oie.example.com:8443/api/extensions/gitsync/promote \
          -u "$(OIE_PROD_USER):$(OIE_PROD_PASSWORD)" \
          -H "X-Requested-With: XMLHttpRequest" \
          -H "X-GitSync-API-Key: $(GITSYNC_API_KEY)" \
          -H "Content-Type: application/xml" \
          -d '<promotionRequest>
            <deploy>true</deploy>
            <overwrite>true</overwrite>
          </promotionRequest>')
        echo "$RESULT"
        echo "$RESULT" | grep -q "<success>true</success>" || exit 1
```
