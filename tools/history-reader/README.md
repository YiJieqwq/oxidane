# Read an Android thread export on the JVM

From the repository root with JDK 17, prepare the CLI classpath and read the included synthetic branch one turn per page. On Windows PowerShell:

~~~powershell
.\gradlew.bat --configure-on-demand :tools:history-reader:cliClasspath
java -cp "tools/history-reader/build/cli/lib/*" io.oxidane.reader.PackageCliKt "tools/history-reader/src/jvmTest/resources/android-format1-branch.zip" 1
~~~

The same Java invocation works on Linux. The classpath directory can also be copied as a unit to another JDK 17 machine. The CLI opens a ZIP read-only, checks the typed row layout and SHA-256 of every member, and retains an in-memory timeline projection. It extracts no files. It accepts up to 32 MiB on disk and inflated, 100,000 logical records, and page sizes from 1 to 128. This consumer validates what it projects. Android retains the additional validation for installing a thread into a live database.

## Inspector fixture

The checked-in ZIP came from the production Android ThreadTransfer exporter in PortableReaderFixtureTest under Robolectric using native SQLite. It contains only synthetic data. Expected before and after SHA-256:

    098827277f5520c896ad86a475b5a26dac237b4f68566532401bb62aeeb24f42

For thread reader-sample, page one is turn:q1 (cursor 1, incomplete). The copied Assistant reply a1 selects version 1, source 636ecea7-f477-4120-b5c3-e220701f4483. Page two is turn:q2 (cursor 2, complete), including a copied User prompt and the local Assistant reply local-answer. Each new fixture export gets fresh source/event identities. To capture another synthetic export, set OXIDANE_SYNTHETIC_READER_ZIP to an unused output path when running the Android fixture test.
