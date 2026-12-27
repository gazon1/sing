# Pkl code generation in Singularity Todo

The `:shared` module applies `dev.gazon1.pkl-kmp` from the
[standalone Pkl plugin](https://github.com/gazon1/pkl-kotlin-gradle-plugin) as a
Gradle included build. To build locally, check out the plugin next to this
repository or pass `-PpklPluginCheckout=/path/to/pkl-kotlin-gradle-plugin` to
`./gw`. Check out the commit in `gradle/pkl-plugin-revision.txt` to match CI.
The shared JVM/Gradle setup action checks out that revision automatically.

Singularity Todo owns the schema and values in `config/app-config`, their
environment allowlist, the optional `local.properties` fallback, and the
policy fixtures in `config/test-fixtures/app-config`. The allowlist's TSV
rows become typed public declarations in `:shared`. Unapproved variables
are absent. Approved variables use a nonempty environment value, a trimmed
property fallback, or an empty string in that order. The standalone plugin
owns evaluation isolation, secret scanning and diagnostic redaction.

The `AppConfig` configuration supplies generated types and `AppConfigValues`
to `commonMain` for Android and JVM Desktop. Its outputs are in
`shared/build/generated/pkl/appConfig`. All three generation entry points
(`generateAppConfig`, `evaluateAppConfig`, and `generateAppConfigValues`)
publish that bundle. The build cache restores the private bundle before
publication. Pkl tools are confined to the build's `pklTools` configuration.

Run the plugin's TestKit suite and the consumer's policy, production and
compilation checks.

```sh
./gw :pklPluginTest :shared:checkAppConfigPolicy
./gw :shared:compileKotlinJvm :shared:compileAndroidMain
./gw :shared:checkProductionAppConfig
```

Supply the public production values listed in the allowlist for the
production check. The check requires the development channels to be empty.
The environment fingerprint and runtime dependency checks are exercised in CI.

For a rollback before the migration merges, create a worktree at the
pre-migration revision. It builds `build-logic/pkl` with the same application
inputs and generated API.

```sh
git worktree add --detach ../sing-pkl-rollback 9304dc03dace8253de90a623b989bd0bcabc3341
```
