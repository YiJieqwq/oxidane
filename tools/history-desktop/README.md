# Oxidane thread reader

From a checkout with JDK 17, enable the optional viewer for this invocation and launch its window:

~~~powershell
.\gradlew.bat -PenableDesktopViewer=true --configure-on-demand :tools:history-desktop:run
~~~

On Linux, use `./gradlew` in the same command. Choose **Open…** and select an Android format 1 thread ZIP. The default page contains up to 16 turns. The size menu also offers one turn per page. **Next** and **Previous** use the last and first cursor on the displayed page. Each turn shows the selected Assistant reply as plain text, with its stored zero-based version number.

For the checked-in sample, open `tools/history-reader/src/jvmTest/resources/android-format1-branch.zip` and choose **1 / page**. Page 1 shows “Selected synthetic version” for turn:q1. Page 2 shows “Synthetic answer” for turn:q2. Previous returns to the first reply. For the 32-turn Redmi export, leave **16 / page** selected. The viewer opens the original archive read-only and uses the CLI's existing validation and size limits.
