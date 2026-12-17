# Thread workspace foundation

The host can provision an explicit, private fixture root with
`ThreadWorkspaceStore.provision(threadId, environment, agent)`. Existing Environment
and Agent records can both be reused across threads. Only their IDs are written.
Each thread directory holds a small versioned `binding.json` and a separate
`files/` directory. The Timeline, its attachments and account state live outside
this allocation. An existing binding must match. Unknown directories, mismatches
and linked allocation entries are rejected.

Calling `session(threadId)` issues a fresh host-side session descriptor. Sessions
within one thread share its binding, logical `agent-<threadId>` identity,
`/workspace-<threadId>` directory and `/workspace` view. No mount or process
is created. A sibling identifier always yields a denial. Raw Timeline databases
and credentials are host-only, even for the same thread. Own-workspace execution
also returns a denial pending independent OS isolation and the existing tool
permission checks. A label, path check or PRoot user cannot grant OS access.

## Defensive reachability check

On an ordinary Linux account with a C compiler and Landlock headers:

```sh
cc -std=c11 -O2 -Wall -Wextra -Werror tools/check-thread-workspace-isolation.c -o /tmp/hydrion-isolation-check
/tmp/hydrion-isolation-check
```

The fixed probe creates four empty synthetic files in a private temporary
directory. Its same-UID control opens all four. On a kernel exposing Landlock,
a child restricts its own regular-file read/write access and checks that only its
own fixture still opens. Exit 0 means this narrow check passed. Exit 77 reports
an unavailable check. Neither result enables application execution. The probe
does not mount anything, invoke Bash, read user files, or measure general
process, descriptor or network isolation.

Codex CLI similarly separates application policy from OS enforcement in its
Linux sandbox. Android documents an isolated service process with its own
restricted access. Applicability to Hydrion's ordinary app and to its supported
Android versions requires device evidence. [Codex Linux sandbox](https://github.com/openai/codex/blob/3d86e43b075adeba2193ec5c22ac92f55afd82e6/codex-rs/linux-sandbox/README.md#L10) · [Android isolated service](https://developer.android.com/guide/topics/manifest/service-element#isolated)

## Android acceptance before any shell or data access

Use dedicated synthetic fixtures. Verify the host and sibling execution realms
are separated by the OS. Two sessions in one thread must see the same assigned
test file. Another thread must be unable to read or write it, including after
process restart. Check that the allocated realm has no path or inherited handle
to the host Timeline, sibling data or credential fixture. Repeat the denial cases
when isolation support is missing and when runtime or user approval is denied.
No Android execution backend is selected or activated by this checkpoint.
