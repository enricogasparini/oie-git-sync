---
type: explanation
audience: Contributors changing the plugin source, who want to test the server hooks and settings panel against a local OIE
---

# Local testing against a self-built OIE

The scripts in this repository get a freshly built plugin running in a local Open Integration Engine (OIE) container, with a working admin console. This page explains why they do what they do. The [script reference](../scripts/README.md) lists every step, file and option.

None of this applies to a production OIE. To install there, download the release ZIP and follow the [installation steps](../README.md#installation).

## The loop

Run the setup once on each machine:

```bash
# One-time setup (per machine)
cp scripts/dev-signing.properties.example scripts/dev-signing.properties
$EDITOR scripts/dev-signing.properties
./scripts/dev-setup.sh

# Every time you change code
./scripts/dev-deploy.sh

# Every time you want to verify the change in the admin console UI
javaws https://localhost:8443/webstart.jnlp
# -> log in as admin/admin, go to Settings -> Git Sync
```

Before you start, [build the engine and fetch the libraries](../CONTRIBUTING.md#building-from-source), and check that you have the [tools the scripts need](../scripts/README.md#what-you-need).

A deploy takes about 15 to 30 seconds. The script builds and signs the plugin and copies it into the container. It then restarts the container and clears the cache of OpenWebStart, the program that downloads and runs the admin console.

You can skip a step to go faster:

- For **server-side** changes only, set `NO_CACHE_PURGE=1`. The container must still have signed base JARs from an earlier `dev-setup.sh` run.
- For **client-side** changes only, set `NO_RESTART=1`, because the container does not need to restart.

## Why the setup is more than a build and a copy

`dev-setup.sh` handles each obstacle between a freshly built JAR and a working settings panel, so you do not have to debug them one by one.

### Obstacle 1: the admin console needs signed JARs

The OIE admin console is a desktop Swing application that OpenWebStart delivers over JNLP (Java Network Launch Protocol). OpenWebStart fetches `https://your-oie/webstart.jnlp` and downloads every JAR that file names into a local cache. It then starts a JVM with those JARs on the classpath and `com.mirth.connect.client.ui.Mirth` as the entry point.

The OIE file declares `<all-permissions/>`, which asks for unrestricted access to files, network and reflection. The Java Web Start security model says that every JAR in such an application **must** have a signature from a certificate that the user trusts.

### Obstacle 2: a self-built OIE has unsigned JARs

An OIE you build from source defaults to `-DdisableSigning=true`, which skips signing. Every JAR in `/opt/oie/client-lib/` and `/opt/oie/extensions/*/` is then unsigned, and the admin console fails to open:

```
Fatal: Application Error: Cannot grant permissions to unsigned jars.
Application requested security permissions, but jars are not signed.
```

To fix this, `dev-setup.sh` generates a throwaway self-signed keystore and runs `jarsigner` over every JAR in the container, about 223 in a typical install. It also imports the certificate into the OpenWebStart `trusted.certs` file, so that OpenWebStart recognises the signature.

You need this once for each container. The signatures survive `docker restart`, but not `docker compose up` from scratch. An official signed OIE release does not need it, so you can [skip the step](../scripts/README.md#skip-a-setup-step).

### Obstacle 3: Reflections 0.9.10 in OIE 4.5.2 fails on JDK 17 and later

With signing sorted, the console starts, but the login fails even though the server is fine. The dialog says: *"There was an error connecting to the server at the specified address. Please verify the server is up and running."*

The real error is in the `javaws` log, in `~/.cache/icedtea-web/log/` or `$JAVA_WS_LOG_DIR`:

```
java.lang.IllegalStateException: zip file closed
    at java.base/java.util.zip.ZipFile.ensureOpen(ZipFile.java:846)
    at java.base/java.util.zip.ZipFile.jarEntries(ZipFile.java:547)
    at org.reflections.vfs.ZipDir$1$1.<init>(ZipDir.java:27)
    at org.reflections.Reflections.scan(Reflections.java:240)
    ...
    at com.mirth.connect.client.core.Client.<init>(Client.java:193)
    at com.mirth.connect.client.ui.LoginPanel$8.doInBackground(LoginPanel.java:426)
```

At startup, `Client.<init>` uses [Reflections 0.9.10](https://repo1.maven.org/maven2/org/reflections/reflections/0.9.10/) (released 2015) to scan for JAX-RS providers and servlet interfaces. That version has a bug in its `ZipDir` iterator: it closes the `ZipFile` handle between `iterator()` and `next()`. The stricter JAR checks in JDK 17 and later then throw the error.

The error happens on a `SwingWorker` background thread. The login panel turns any failure there into the generic connection message, so the login fails every time.

This is an **OIE upstream problem**, and the plugin does not cause it. It affects any plugin, any developer and any admin console on JDK 17 or later against OIE 4.5.2.

To fix it, `dev-setup.sh` puts the content of Reflections 0.9.12, which has the same API without the `ZipDir` bug, into `/opt/oie/client-lib/reflections-0.9.10.jar`. The filename stays the same so that the JNLP reference still resolves. The script signs the file with the development certificate, then pushes it into the container.

Someone should report this to the OIE project as a JDK 17 compatibility bug that needs a newer Reflections version. Once a fix reaches an OIE release, nobody needs the `patch-reflections` step, and you can delete it from `dev-setup.sh`.

### Obstacle 4: OpenWebStart picks JDK 21 by default

On its first run, OpenWebStart downloads Adoptium 21 into `~/.cache/icedtea-web/jvm-cache/`. The OIE JNLP file declares `<j2se version="1.9+"/>`, which matches the newest Java it knows about, so it picks 21.

JDK 21 still causes related failures in OIE class scanning, even with Reflections 0.9.12. Some of the older client libraries assume JDK 17 behaviour for `ClassLoader.getResource()`, module access and reflective calls on `java.awt.Component`.

To fix it, `dev-setup.sh` writes `~/.cache/icedtea-web/jvm-cache/cache.json` with a local Zulu 17 JDK as the only active runtime. Get one through SDKMAN (`sdk install java 17.0.18.fx-zulu`) or your distribution's packages.

## Debugging a broken deploy

| What you see | Cause and fix |
|---|---|
| `NoClassDefFoundError` for a class in the plugin | You added a class that both the server and the console use. Edit `build.xml` so that it goes into `gitsync-shared.jar`. OpenWebStart sends only the SHARED and CLIENT libraries to the console, and never the SERVER library |
| The console opens, but **Settings > Git Sync** shows a stack trace | Usually the same cause. Find the missing class in the `Caused by:` chain and check which JAR has it |
| `Cannot grant permissions to unsigned jars` | You probably ran `ant clean build` directly, which leaves the JARs unsigned. Run `dev-deploy.sh`, which signs them |
| `error connecting to the server` on login | Look at the `javaws` log. If it says `zip file closed`, the Reflections fix is gone, most likely because you recreated the container. Run `dev-setup.sh` again, which is safe to repeat |
| `Cannot grant permissions` or a signature error after you regenerate the keystore | Different certificates signed the base JARs and the plugin JARs. Run `FORCE_RESIGN=1 ./scripts/dev-setup.sh`, then `./scripts/dev-deploy.sh` |

## If you lose the keystore

Run both scripts again, and they recover for you:

```bash
./scripts/dev-setup.sh        # regenerates keystore, re-signs base JARs,
                              # refreshes the trusted cert on every container
./scripts/dev-deploy.sh       # rebuild + sign + deploy the plugin with the new key
```

Git ignores `scripts/dev-keystore.jks`, so your signing key and password never reach Git. It also means a fresh clone, a clean checkout or a tidy-up removes it with no warning. Back it up if you want to keep the same signing identity.

A new keystore reuses the alias `gitsync-dev` but holds a **different certificate**. OpenWebStart grants all permissions only when a **trusted** certificate signed every JAR on the console classpath. The base JARs, the plugin JARs and the trust store must all match the new certificate, or the console launch fails.

The script checks the certificate's **SHA-256 fingerprint**, so it notices the change. It then signs every base JAR again and replaces the old trust store entry. An earlier version checked only the alias, so it skipped containers that still had the old certificate.

To force this when the fingerprints already match, run `FORCE_RESIGN=1 ./scripts/dev-setup.sh`. Use it if you suspect a partly signed container, or want to change the key on purpose. Signing every base JAR again across the containers takes a couple of minutes.

## Reverting all of this

The scripts change only your user account and the development containers. Nothing is system-wide and nothing needs `sudo`.

```bash
# Keystore + config
rm -f scripts/dev-keystore.jks scripts/dev-keystore.cer scripts/dev-signing.properties

# OpenWebStart config overrides
rm -rf ~/.cache/icedtea-web/cache ~/.cache/icedtea-web/jvm-cache/cache.json
# (the trust store entries can be cleaned via `itw-settings` GUI)

# Container-side changes disappear on container recreation:
docker compose down && docker compose up -d
```

A plain restart keeps the container changes. Recreating the container gives you a fresh, unsigned OIE install.
