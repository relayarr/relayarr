# What this folder expects of each program

The same files are in Couchdog, Relayarr and the connectors, so what differs is each one's own, in the folder above this
one. `check.py` holds what's marked; the compiler holds the names below it.

**`Program.cs`**, its commands:

- `run` is `Running.Run(settings)`. (checked)
- `start` and `open` call `Running.LetStart(settings)` before they start the task: a stopped one's process is still
  there, so the task alone does nothing. The icon's click runs `open`. (checked: two calls)
- `unregister` calls `Stopped.Clear(settings)`. (checked)
- `stop` sets `settings.StopEvent`, then waits for `settings.Lock`.

**What updates it by running its Setup** does nothing while `HKCU\Software\<Id>-Stopped` is there, just before it runs it
too: Setup would start what they stopped. That's `update.ps1` beside the `starter` folder, or the file a line in `Own.cs`
names, from the folder `starter` is in: `// Updated by: ../app/update.py`. (checked: it names the key,
with the `<id>` of the `.xml` beside the `starter` folder)

**`Own.cs`**, a static class:

- `MayRun(settings)`: false where it mustn't run now.
- `Look(settings)`: before each start, and each minute it runs. It must return at once.
- `WhyNot(settings)`: what keeps it from starting, short, as its menu says it ("X is using port 1234"); null where
  nothing does.

**`Runner.Answers(settings)`**: whether this install's own program answers, and nothing else in its place.

**`Settings`**: `Id`, `Name` (what people call it), `Lock`, `StopEvent`, `StartEvent`, `Logs`, `Saving`, `KeepsAwake`,
`StartWithin`, `Executable`, `Arguments`, `WorkingDirectory`, `Env`.

**The program it runs** ends on Ctrl+C within `Running.StopWithin`.

**Its exe** stays at one path, by one name, through updates: Windows knows by it whether they hid its icon. It's built with
`starter.manifest` and an icon.
