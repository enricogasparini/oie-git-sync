---
type: how-to
audience: Developers running or adapting their own fork, who then build, test and install the plugin
---

# Contributing

This project is **not open to external contributions**. Fork it if you need a change, and maintain your own copy. The [Mozilla Public License 2.0](./LICENSE) is for exactly that, and you are free to do so.

A sole developer writes and maintains `oie-git-sync` for a specific healthcare integration context, and publishes it for use and transparency. There is no public issue tracker, and the maintainer does not review or accept unsolicited pull requests.

The rest of this document helps you build and test your own fork.

## Building from source

### Prerequisites

- JDK 17 or later.
- Apache Ant 1.10 or later.
- A local clone of the Open Integration Engine (OIE) source at `../engine`. You can change the path with `engine.dir` in `build.properties`.

Get the plugin source, if you have not already:

```bash
git clone https://github.com/enricogasparini/oie-git-sync.git
cd oie-git-sync
```

You must build the engine first:

```bash
cd ../engine/server
ant -f mirth-build.xml -DdisableSigning=true -DdisableTests=true
```

CI builds against one fixed engine commit, `OIE_ENGINE_REF` in `.github/workflows/ci.yml`. Use the same commit if your build behaves differently.

### Build

Run these from the root of the plugin repository:

```bash
ant fetch-libs       # Download JGit and dependencies (first time only)
ant fetch-tools      # Download Checkstyle + SpotBugs (first time only)
ant fetch-test-libs  # Download JUnit, Mockito, JaCoCo, google-java-format (first time only)
ant build            # Compile and produce dist/gitsync-<version>.zip
ant clean build      # Full rebuild
```

The full local gate takes well under a minute:

```bash
ant clean build test coverage-enforce checkstyle format-check spotbugs
```

### Install into a local OIE server

Extract `dist/gitsync-<version>.zip` into the OIE server's `extensions/` directory and restart OIE. A new **Git Sync** tab appears in Settings.

### Local test loop against a running OIE container

Use the scripts in [`scripts/`](./scripts/README.md) to test a change through the OIE admin console, against one or more local containers:

```bash
cp scripts/dev-signing.properties.example scripts/dev-signing.properties
$EDITOR scripts/dev-signing.properties     # set container names and URLs
./scripts/dev-setup.sh                     # one-time per machine
./scripts/dev-deploy.sh                    # every rebuild
```

[Local testing](./docs/local-testing.md) explains why a self-built OIE needs this setup.

## Find your way around

| Path | Holds |
|---|---|
| `src/` | Plugin source. `GitSyncPlugin` is the server entry point, `GitRepoManager` runs Git and `PromotionService` imports from Git |
| `test/` | Unit and integration tests |
| `build.xml`, `build.properties` | The Ant build, with library versions, the plugin version and the engine path |
| `config/` | Checkstyle rules and SpotBugs exclusions |
| `scripts/` | Local testing scripts |

The build puts classes that the server and console share into `gitsync-shared.jar`. The console never loads `gitsync-server.jar`.

## Code style and tests

These rules are here for anyone maintaining a fork:

- **Java 17**, with `source="17" target="17" release="17"`.
- **google-java-format** for `src/` (2-space indent, 100 columns). Run `ant format` to reformat and `ant format-check` to verify.
- **Checkstyle** on `src/` (Google Java style, relaxed to 120 columns). Run `ant checkstyle`.
- **SpotBugs** for static bug analysis. Run `ant spotbugs`.
- **No emojis** in source files or log messages, and **UK English** in user-facing messages and documentation.
- Prefer clarity over cleverness, and follow the existing patterns in the module.

Run `ant test` for the unit and integration tests under `test/` (250+ tests). They use **JUnit 5** with **Mockito** (inline mock maker), and real temporary JGit repositories where needed. They never touch a live OIE instance or the network.

Run `ant coverage-enforce` for the JaCoCo gate of 80% line and 70% branch coverage. The gate leaves out the classes that need a running engine or console:

- `GitSyncPlugin`
- `PromotionService`
- `GitSyncServlet`
- `SyncEventLogger`
- `GitSyncClient`
- `GitSyncSettingsPanel`

## Reporting security issues

Please do not disclose security vulnerabilities publicly. See [`SECURITY.md`](./SECURITY.md) for the private reporting process.
