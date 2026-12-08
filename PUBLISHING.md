# Publishing this fork

Only **Toonkotsu** and **MangaDot** are built and published. Their APK packages are:

- `eu.kanade.tachiyomi.extension.s0mething.toonkotsu`
- `eu.kanade.tachiyomi.extension.s0mething.mangadotnet`

These are separate installs from upstream. Source IDs remain unchanged; do not keep
both upstream and fork copies of the same source enabled.

## One repository

- `main`: extension sources and workflows.
- `repo`: generated `index.json`, gzipped `index.pb`, extension-list `index.html`,
  and release content hashes.
- Releases in this repository: signed APKs and JARs, linked from the indexes.
- GitHub Pages: the generated extension list and indexes.

Add this URL to your reader after the first successful CI run:

```text
https://raw.githubusercontent.com/S0methingSomething/extensions-source/repo/index.pb
```

Website: <https://s0methingsomething.github.io/extensions-source/>

## Setup

1. Enable Actions on the fork.
2. Under **Settings → Pages**, select **GitHub Actions** as the source.
3. Configure the following Actions repository secrets:

   | Secret | Value |
   | --- | --- |
   | `SIGNING_KEY` | Base64-encoded release keystore (PKCS12 or JKS) |
   | `ALIAS` | Alias of its signing key |
   | `KEY_STORE_PASSWORD` | Keystore password |
   | `KEY_PASSWORD` | Signing key password |

   A persistent signing key and these four secrets were provisioned for this fork.
   Keep a secure backup of the keystore and credentials; GitHub secrets cannot be
   downloaded later. Never commit signing material or replace the key for routine updates.

4. Push a source/workflow change to `main`, or run **CI → Run workflow** on `main`.

The workflow tests and release-lints both extensions and their custom shared
libraries, builds both signed extensions, bootstraps the `repo` branch if needed,
publishes releases using the built-in `GITHUB_TOKEN`, updates both indexes, and
deploys the website. No separate repository, bot account, or PAT is required.
Unchanged builds reuse the existing release URLs instead of uploading duplicate assets.
The repository signing fingerprint is derived from the release certificate.

Pull requests run the same checks without release secrets. Their test APKs use a
debug signature and are not published to the repository index.
