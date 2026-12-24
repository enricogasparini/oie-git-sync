---
type: how-to
audience: Pipeline engineers, adding a step that imports approved OIE changes from Git after a merge
---

# Promote from a pipeline

After a pull request merges, a pipeline can tell the target Open Integration Engine (OIE) server to import the change. It does this with one HTTPS call to the plugin's promotion endpoint.

The target fetches the base branch and imports what changed since its last promotion. The first promotion imports everything.

The call can also deploy the channels, which starts them with the new configuration. The [reference](reference.md#promotion-request) lists every request and response field.

**A promotion also deletes.** It removes any channel, library or group that someone deleted in Git since the last promotion, and a pipeline gets no confirmation prompt. The [preview](#preview-the-change) shows these as `REMOVE` records.

## Before you start

- Set up the target with the same remote URL, base branch and credentials as the source, as in [Set up a node](using-git-sync.md#set-up-a-node).
- Create an OIE user for the pipeline. See [Permissions](reference.md#permissions) for what limits that user.
- Decide whether to set an [API key](reference.md#properties-the-panel-does-not-show) on the target as a second check. Callers must then send the key as well as the login.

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

Check `<warnings>` in the response too. It names each code template that has no code in Git, which a promotion skips, leaving any copy on the target as it is.

These warnings do not make a promotion fail. Before you promote again, [repair the files in Git](upgrading.md#repair-git-and-the-targets).

## Promote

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

After an error, fix the cause and promote again. The target remembers the last commit that imported cleanly, so the next run retries the failed artefacts.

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
