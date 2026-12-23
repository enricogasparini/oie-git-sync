<!--
type: reference
audience: Contributors running the local testing scripts, looking up a step, file, option or requirement
-->

# Development scripts

These scripts build, sign and deploy the plugin to a local Open Integration Engine (OIE) container for testing. **A production installation does not need them**, so follow the [installation steps](../README.md#installation) there instead.

[Local testing](../docs/local-testing.md) explains why each step exists, how to debug a deploy and how to undo everything.

## Quick reference

```bash
cp scripts/dev-signing.properties.example scripts/dev-signing.properties
# edit scripts/dev-signing.properties to match your container names / URLs
./scripts/dev-setup.sh        # one-time
./scripts/dev-deploy.sh       # every rebuild
```

## What you need

| Requirement | Notes |
|---|---|
| Linux | The runtime entry the setup script writes for OpenWebStart is for 64-bit Linux |
| A running OIE container | With OIE in `/opt/oie`. The signature check uses `/usr/lib/jvm/zulu17/bin/keytool` in the container, and without it the setup signs the base JARs on every run |
| A built engine and the plugin libraries | See [Building from source](../CONTRIBUTING.md#building-from-source) |
| `keytool` and `jarsigner` | From a JDK. A JRE does not have `jarsigner` |
| `ant`, `docker`, `openssl`, `curl`, `tar` and `unzip` | On your `PATH` |
| OpenWebStart (`javaws`) and a Zulu 17 JDK | To open the admin console |

## Files

| File | Purpose |
|---|---|
| `dev-signing.properties.example` | Template for the local configuration. Copy it to `dev-signing.properties` and edit |
| `dev-signing.properties` | Your local configuration, with the keystore password and container names. **Git ignores it** |
| `dev-keystore.jks` | Self-signed keystore that `dev-setup.sh` generates. **Git ignores it** |
| `dev-setup.sh` | One-time environment setup. You can run it again safely |
| `dev-deploy.sh` | Builds, signs, pushes and restarts after each change |

## Settings in `dev-signing.properties`

| Key | Default | Purpose |
|---|---|---|
| `keystore.path` | `scripts/dev-keystore.jks` | Keystore file |
| `keystore.alias` | `gitsync-dev` | Name of the key in the keystore |
| `keystore.password` | `gitsync-dev` | Keystore password |
| `keystore.dname` | `CN=gitsync-dev, OU=Local Development, O=Local Development, C=GB` | Name on the certificate |
| `keystore.validity` | `3650` | Certificate life in days |
| `containers` | `engine-oie-1` | Containers to use, with spaces between them |
| `urls` | `https://localhost:8443` | Admin console address of each container, in the same order |
| `restart.after.deploy` | `true` | Whether `dev-deploy.sh` restarts the containers |
| `clear.openwebstart.cache` | `true` | Whether `dev-deploy.sh` clears the OpenWebStart cache |

To override `containers`, name them on the command line: `./scripts/dev-deploy.sh engine-oie-1 engine-oie-prod-1`. Both scripts accept this.

## What `dev-setup.sh` does

| Step | What it does | Why |
|---|---|---|
| 1. Keystore | Generates a self-signed `dev-keystore.jks` if missing | The console needs signed JARs. Self-signed is fine for local testing, but never use this keystore for anything that leaves your machine |
| 2. Base JARs | Signs about 223 JARs in each container: every JAR under `/opt/oie/client-lib` and `/opt/oie/extensions` | A self-built OIE has unsigned JARs. The container has no `jarsigner`, so the script copies the JARs out with `tar`, signs them and copies them back |
| 3. Reflections | Replaces the content of `reflections-0.9.10.jar` with version 0.9.12, and signs it | Version 0.9.10 breaks every login on JDK 17 and later |
| 4. Signing certificate | Imports the development certificate into `~/.config/icedtea-web/security/trusted.certs` | OpenWebStart then trusts anything the certificate signed |
| 5. TLS certificates | Imports the certificate of each OIE server into `~/.config/icedtea-web/security/trusted.jssecerts` | Without it, OpenWebStart cannot fetch `webstart.jnlp`. It fails with `unable to find valid certification path to requested target` before it checks any JAR |
| 6. Java version | Points OpenWebStart at a local Zulu 17 JDK, in `~/.cache/icedtea-web/jvm-cache/cache.json` | OpenWebStart otherwise picks Java 21, which fails in other ways. The script looks for a JDK from SDKMAN first, then in common system paths |

### Skip a setup step

Set the variable to `1` to skip a step you already have in place.

| Variable | Skips step |
|---|---|
| `SKIP_KEYSTORE` | 1 |
| `SKIP_BASE_SIGNING` | 2, which an official OIE release does not need, because it already has signed JARs. Set `SKIP_REFLECTIONS` and `SKIP_TLS_TRUST` as well, or the script stops with an `unbound variable` error. If you need steps 3 or 5, leave step 2 on |
| `SKIP_REFLECTIONS` | 3 |
| `SKIP_TRUST_CERT` | 4 |
| `SKIP_TLS_TRUST` | 5 |
| `SKIP_JVM_PIN` | 6 |

`FORCE_RESIGN=1` does the opposite for steps 2 and 4: it signs the JARs and refreshes the trusted certificate even when they already match.

## What `dev-deploy.sh` does

1. Runs `ant clean build`, which produces `dist/gitsync-<version>.zip`.
2. Extracts the ZIP into a temporary directory.
3. Signs every JAR there with the development keystore. There are three plugin JARs and four libraries: JGit, JGit SSH, JSch and SLF4J.
4. Deletes `/opt/oie/extensions/gitsync` in each container and copies in the signed files.
5. Restarts each container. Set `NO_RESTART=1` to skip this.
6. Ends any running `javaws` with `pkill -9` and clears `~/.cache/icedtea-web/cache`, so that the next launch downloads everything again. Set `NO_CACHE_PURGE=1` to skip this.
7. Prints the `javaws` command that opens the admin console.
