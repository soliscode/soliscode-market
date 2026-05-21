Add a Maven dependency to `market/pom.xml`.

Usage: `/add-dep groupId:artifactId:version`
Example: `/add-dep org.junit.jupiter:junit-jupiter:5.10.2`

Steps:
1. Parse `$ARGUMENTS` as `groupId:artifactId:version` (version is optional — omit for managed deps).
2. Read `market/pom.xml` and add the dependency inside a `<dependencies>` block (create it if absent).
3. If a `<dependencyManagement>` section exists, check whether the version is already managed before adding a `<version>` tag.
4. Run `cd market && mvn dependency:resolve` to verify the dependency resolves successfully.
5. Report the resolved version that was added.
