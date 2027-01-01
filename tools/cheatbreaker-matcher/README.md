# CheatBreaker matcher

CheatBreaker 1.8.9 does not use vanilla, MCP or Ornithe names. It renames every
game class and member itself, so TagEssentials needs a table of its names. This
tool works that table out by comparing a CheatBreaker client with the vanilla
1.8.9 jar. It only reads the two files; it does not run or change the client.

The names change with every build (none of the class names TagEssentials uses in
the 2026-01-06 build exist in the 2026-12-29 one), so each build gets its own
table in `builds/`, named after the build's date. TagEssentials recognises the
running build by its Minecraft class and shows "This CheatBreaker version is not
supported yet" when none fits.

## Adding a build

1. Start CheatBreaker 1.8.9 once so its launcher downloads the current client.
   It is saved as `%APPDATA%\CheatBreaker\downloads\versions\1.8.9\1.8.9.patch`.
   The `releaseTime` in the `1.8.9.json` beside it gives the build date.
2. Run the matcher from the repository root. It needs a JDK, the vanilla 1.8.9
   jar, and the `asm`, `asm-tree` and `asm-commons` 9.5 jars.

   ```powershell
   $asm = "$env:USERPROFILE\.m2\repository\org\ow2\asm"
   $cp = "$env:TEMP\cb-matcher;$asm\asm\9.5\asm-9.5.jar;$asm\asm-tree\9.5\asm-tree-9.5.jar;$asm\asm-commons\9.5\asm-commons-9.5.jar"
   javac -cp $cp -d "$env:TEMP\cb-matcher" tools\cheatbreaker-matcher\CheatBreakerMatcher.java
   java -Xmx4g -cp $cp CheatBreakerMatcher match "$env:TEMP\matches.tsv" "$env:APPDATA\CheatBreaker\downloads\versions\1.8.9\1.8.9.patch" "$env:APPDATA\.minecraft\versions\1.8.9\1.8.9.jar"
   ```

3. Generate the table, using the build date as its name:

   ```powershell
   node tools\generate_cheatbreaker_mappings.js 2026-01-06 "$env:TEMP\matches.tsv"
   ```

   It stops if a class TagEssentials needs was not matched, and warns about
   unmatched members. `bmh.d()V` is a known warning.
4. Rebuild, then check every feature in the game. Hold and release Snaplook on
   Left Alt as part of that: CheatBreaker's own "Drag to Look" can use the same
   key, and both change the camera (see `UpdateSnaplook`).

Run `node tools\generate_cheatbreaker_mappings.js` without arguments after
changing which names `TagEssentialsMod.cpp` looks up. That only rewrites the
header from `builds/`; a name the tables do not have yet needs steps 2 and 3.

## Checking a match

Matches are inferred, so a wrong one is possible. Each row in `matches.tsv` ends
with a score (how alike the two are, up to 1) and a margin (how far ahead of the
next best candidate it is). Look at rows with a low margin first, and compare the
two with `javap -p -c`.

Graded against a real Lunar Client dump with its names hidden, the matcher got
99.9% of its class matches, 99.6% of fields and 99.8% of methods right.
