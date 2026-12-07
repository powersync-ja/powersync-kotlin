# Powersync Kotlin SDK

## How to make a release

1. Update `LIBRARY_VERSION` in `gradle.properties` in the root.
2. Add an entry to the `CHANGELOG.md`.
3. Make a PR and merge it.
4. Pull `main` (which now contains your merged PR) and create a tag matching the version, e.g.
   `git tag v1.1.0`.
5. Push that tag and manually trigger the GitHub action `Release` on that tag. This will:
   - Create a release to Maven Central.
   - Create a draft release on Github.
6. Copy relevant entries from the changelog into the draft release and make it public!
