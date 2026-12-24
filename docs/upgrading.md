---
type: how-to
audience: OIE administrators upgrading the plugin from version 1.0.1 or earlier, who need to check and repair code templates in Git
---

# Upgrade from version 1.0.1 or earlier

Versions up to 1.0.1 could commit the templates of a code template library to Git **without their code**. Importing such a file then removed the code from the target Open Integration Engine (OIE) server. Upgrade every server, then check your Git repository.

Only **Commit to Git** caused this. Files that **Snapshot to Git** wrote are complete.

## Upgrade the plugin

1. Install the new version on each OIE server, as in [Installation](../README.md#installation).
2. Do not import on any server until you have checked Git. The new version skips a template without code, but an older one removes the code from the target.

You can keep your pending changes. The new version loads each pending library from OIE again before it commits, and refuses the commit if any code is missing.

## Check your files in Git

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

## Remove a template that is in two libraries

Versions up to 1.0.1 left the old file in Git when a template moved to another library. An import that includes both libraries then fails with `belongs to more than one library`, and imports no libraries.

To fix it, follow steps 2 to 5 above on the server that has the template in the correct library. The snapshot replaces the folder of every library, so the extra file goes.
