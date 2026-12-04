# Changelog

## Unreleased

### New

- **`hotswan setup` applies the HotSwan Gradle plugin for you.** It adds the plugin to the version
  catalog (or by id and version without one), registers it in the root build script, applies it in
  your app module, adds `mavenCentral()` to the plugin and project repositories when it is missing,
  and adds the settings plugin when Gradle isolated projects is on. Without `--apply` it only prints
  the edits. With `--apply` it reads the Gradle build again and puts every file back if a write fails
  or Gradle does not then apply the plugin. A Kotlin version below 2.3.20, a module without the
  Compose compiler plugin, a HotSwan version older than 2.3.0 already in the build, and a build with
  several app modules are refused with the manual step instead. It also applies the plugin to the
  Compose modules HotSwan cannot reach on its own because Gradle configures them first, such as a
  Kotlin Multiplatform UI module next to a thin Android app; `hotswan doctor` now warns about those.
- **A skill that sets HotSwan up.** `hotswan agent init` now writes two Claude Code skills:
  `hotswan-setup` installs the CLI, applies the plugin, launches the app and verifies a first reload,
  and `hotswan` runs the edit, reload and verify loop. The repository is also a Claude Code plugin
  marketplace with the same skills: `/plugin marketplace add skydoves/compose-hotswan`, then
  `/plugin install hotswan@hotswan`.

### Fixed

- **`hotswan reload` right after a build no longer reports "no code change" for an edit it never
  compiled.** Gradle's file-system watching could miss an edit made the moment the previous build
  ended and skip the compile; the CLI now runs Gradle with `--no-watch-fs`.
- **`curl -fsSL https://hotswan.dev/install.sh | sh` works on macOS.** The installer stopped with
  "unbound variable" under macOS's `/bin/sh`.
- **Modules that use kapt build again.** With kapt in the same module (`org.jetbrains.kotlin.kapt` or
  `com.android.legacy-kapt`), `kaptGenerateStubs…Kotlin` failed with "compilerOptions.freeCompilerArgs
  doesn't have a configured value". kapt's stub task now takes HotSwan's compiler flags from its
  compile task, as kapt intends.
- **An anonymous object with a suspend function in a property initializer no longer fails D8.**
  `private val store = object : Store { override suspend fun ... }` (also in an `init` block or a
  constructor default) failed the build with "Multiple annotations of type DebugMetadata". From Kotlin
  2.4, such an object calling `launch { }` or holding a function reference built, but threw
  `NoClassDefFoundError` on a device when that code ran. HotSwan cannot copy such an object for its
  constructor helpers, so the class that creates it stays a regular compiled class: it runs as usual,
  and edits to it need a rebuild. Declaring the object as a named nested class keeps the class
  hot-reloadable. The IDE names such a class when you edit it.
- **Gradle isolated projects work on Gradle 9.7 and newer.** From Gradle 9.7 every module failed to
  configure with "Project ':app' cannot access Gradle.extensions", the settings plugin applied or not.
  HotSwan now takes what the settings plugin knows from each module's own properties and keeps
  build-wide state in a build service. Update the settings plugin and the Gradle plugin together.
- **An inline function with a `crossinline suspend` block no longer breaks the modules that call it.**
  `inline fun LifecycleOwner.watch(crossinline block: suspend CoroutineScope.() -> Unit)` declared in
  one module and called from another failed at launch, before any edit: `IllegalArgumentException:
  Expected receiver of type ...watch$1` or a `NullPointerException` on the block. HotSwan rewrote the
  coroutine inside the inline function, and the Kotlin compiler copied that rewrite into every caller
  in another module. Coroutines inside non-private inline functions now stay as compiled; each
  caller's own copy still hot reloads. An edit to the coroutine in the inline function itself needs a
  rebuild, as an edit to an inline function's body already did for its callers.
- **`hotswan reload --json` and `hotswan mcp` write UTF-8 on Windows.** Screen text with a character
  outside ASCII (`Straße`) arrived in the Windows code page, which JSON readers and MCP clients
  reject.
- **`hotswan reload` names Compose Multiplatform resource edits instead of reporting no change.** An
  edit under `composeResources/` (strings, drawables, fonts) now answers that it needs `hotswan run`
  or `hotswan reload --restart`, which rebuilds and reinstalls; a file you name that HotSwan does not
  reload is named too. A project checked out under a directory called `res` no longer treats every
  XML file as a resource.
- **The IDE's save watchdog no longer warns after a successful reload on Windows.** Every save
  ended in "save watchdog (never-admitted)" about 15 seconds after it reloaded, because the same file
  was recorded with `/` and admitted with `\`.
- **The IDE finds the application ID when the build computes it.** `applicationId = appId.get()`
  from a Gradle property, or any value that is not a quoted literal, left it empty, so
  `hotswan_build_and_install` did not launch the app and `hotswan_run_preview` failed. The ID now
  comes from the built APK's `output-metadata.json` (with the variant's suffix), and the tools that
  still cannot find it say how to set it.

## 2.4.0

2.4.0 adds `hotswan`, a command line that hot reloads your app without the IDE, for you or a coding
agent, and supports Kotlin 2.5.0 and Gradle isolated projects. It also fixes the build failures,
launch crashes and blank screens reported since 2.3.0.

### Upgrading

- **Update the IDE plugin and the Gradle plugin together, then run your app once before your first
  save.** As since 2.2.0, a structural save into an app another HotSwan version built is refused before
  anything is applied, with a message saying to run the app once. On the iOS simulator, the first reload
  after the update rebuilds HotSwan's reload caches once.

### New

- **`hotswan`, a command line for hot reload without the IDE.** Install it with `cli/install.sh`, then
  `hotswan run` builds and launches the app and `hotswan reload` pushes your edits. Each reload checks
  the screen from outside the app: a before/after screenshot diff that ignores the screen's own
  animation, the text that appeared or disappeared, and a crash check. It writes `compare.png` and
  `zoom.png`, prints compile errors as `file:line:column`, and on any failure writes an issue-ready
  `report.md` with versions, device, Gradle and device logs (paths rewritten to `<project>` and `~`).
  `hotswan ui` reads the screen as text and taps, types and scrolls through the app's own semantics.
  `--json` and fixed exit codes make every command usable by coding agents, and `hotswan agent init`
  writes a Claude Code skill. Needs the HotSwan Gradle plugin 2.3.0 or newer (older plugins accept
  reloads only from the IDE).

- **`hotswan reload --restart` applies what cannot be hot reloaded and brings you back.** A change that
  needs a fresh process (or crashed the app), and resource or manifest edits, are applied by rebuilding
  and relaunching; the path you took to the current screen, recorded from your `hotswan ui` actions, is
  walked again, and the screen is compared with the one before the change.

- **Journeys.** `hotswan journey save <name>` keeps the path to the current screen; `journey run` and
  `hotswan run --journey <name>` walk it again after any restart.

- **`hotswan watch`** reloads on every save, and **`hotswan mcp`** is an MCP server that needs no IDE:
  reload and screenshot results carry their images inline (`hotswan agent init --mcp` registers it).

- **Kotlin 2.5.0 support.** With HotSwan applied, every Kotlin 2.5.0 compile failed with an internal
  compiler error (`NoSuchMethodError: IrPluginContext.getMessageCollector()`): Kotlin 2.5 removed that
  API. The compiler plugins now use one that every supported Kotlin version has. Kotlin 2.5's Compose
  also builds the content lambdas that capture nothing (`ComposableSingletons`) differently, and HotSwan
  follows it: an edit inside such a lambda reloads on Android, and the iOS delta carries such lambdas
  again. A Compose Multiplatform app was built and hot reloaded on the iOS simulator with Kotlin 2.5.0.

- **A warning when the project's Kotlin is newer than any HotSwan was verified with** (2.5.0 for this
  release). A new Kotlin line can change what Compose generates, and a reload could then show nothing;
  the warning names both versions and what to do.

- **Gradle isolated projects.** A build with `org.gradle.unsafe.isolated-projects=true` failed to
  configure as soon as HotSwan was applied. Add the new settings plugin,
  `id("com.github.skydoves.compose.hotswan.settings")` in `settings.gradle.kts` (Gradle 8.8 or newer),
  and HotSwan applies itself to your Compose modules and configures and builds with isolated projects
  on, for Android, Compose Desktop and iOS simulator projects. Without the settings plugin, the build
  log and every reload that finds nothing to send name the line to add. The `hotswan` CLI reads
  isolated-projects builds too.

### Fixed

- **Apps without Material3 no longer crash at launch.** The runtime's launch check also required
  Material3, which only an internal fixture uses, so an app on Material 2 or on `foundation` alone
  crashed as soon as it started with "Compose runtime is missing from the host app's dependency graph".

- **Android KMP libraries without Android resources reload, and run, correctly.** A module using
  `com.android.kotlin.multiplatform.library` has Android resources off by default, and its classes
  shipped instrumented but without the baseline the interpreter runs them from: every call into them
  returned a default value, so code never ran (a DI setup in such a module was skipped and the app
  crashed at launch with an unrelated error). The app now packages these modules' baselines with its
  own, from included builds too. Nothing changes in your build files.

- **A static that hot-reloaded code writes on a class from the installed app now reads back what was
  written.** The write went to HotSwan's copy while the read came from the app. On Kotlin 2.5 this
  blanked the first screen of every app: Compose creates each `ComposableSingletons` lambda the first
  time it is read, the interpreter read it back as `null`, and the screen failed with `Parameter
  specified as non-null is null: … parameter content`.

- **Instrumented code no longer fails where HotSwan cannot start, which broke Compose Previews.**
  Android Studio's Preview runs your composables without the app, so they threw `IllegalStateException:
  Interpreter.dispatch called before the runtime was initialized`. Each instrumented function now keeps
  its compiled body and runs it when no HotSwan dispatcher can start; on a device, and in a desktop app
  packaged for hot reload, every call still goes through HotSwan as before. The compiled bodies make
  a debug APK larger, by 0.4% to 3.5% in the apps we measured (more with many composables); the
  classes they generate are left out of hot reload pushes and of the packaged baseline.

- **A function returning its own anonymous object no longer blanks the screen.** `private fun make() =
  object : Listener { ... }` failed at runtime on a device and blanked the screen around its caller,
  and threw `ClassCastException` in Compose Preview. Such a function stays a regular compiled function
  (its callers still hot reload); the IDE names it when you edit it, and declaring its return type
  (`: Listener`) makes it hot-reloadable.

- **Value classes over `String` (or any other reference type) work in instrumented code.** `copy()` on
  a data class holding one threw `IllegalArgumentException: Can not set final java.lang.String field`,
  a function taking one could see the wrapper where it read the value (a `Map` lookup by `id.value`
  missed), and a function returning a nullable one, a data class `component1()` included, threw
  `ClassCastException`. Value classes over primitives were not affected.

- **Gradle sync no longer fails with "It is too late to add actions as the callbacks already
  executed".** When an Android Compose library is configured before the module you apply HotSwan to
  (`:analytics` beside `:app`, or `:feature-a` beside `:apps:androidApp`), HotSwan can no longer wire
  it. Sync now succeeds and a warning names those modules and the one-block fix in the root build
  file that brings them back into hot reload. A reload with nothing to push names them again, since an
  edit there compiles but cannot reach the app.

- **Functions returning a value class with a private constructor compile.** Returning Compose's
  `KeyboardType` or `ImeAction` (or any value class from another module whose constructor is private)
  from an instrumented function crashed the compile with `Value class ... has no primary constructor`.

- **Subclasses of your own classes no longer crash the build with `Expected value generated with
  NEW`.** A class extending another class of yours failed to compile (`Couldn't transform method
  node: hotswanInit`) when its constructor, a property initializer or an `init {}` block used an
  inline function that allocates (`map {}`, `filter {}`, `mutableListOf()`, `require`, `error`,
  `buildString`), a range (`0..n`), a local `var` changed inside a lambda, or, on JVM 1.8, a string
  template. Such classes, and those that were left out of hot reload for constructing an object in
  their constructor (an anonymous object, a `throw`, a suspend lambda), now hot-reload their functions.

- **Coroutine chains in property initializers no longer crash the Kotlin compiler.** A property whose
  initializer nests a suspend lambda inside another lambda (`flow.flatMapLatest { ...scan { } }`,
  `mapLatest { ... ::reference ... }`) failed with `class in initializer should have been moved out by
  LocalDeclarationPopupLowering` or `Inherited platform declarations clash`.

- **`flow.collect(::privateFunction)` no longer crashes the Kotlin compiler.** A reference to a
  private function passed where a `fun interface` is expected (`FlowCollector`, your own SAM types)
  failed the build with `Dispatch receiver type ..._INTERP is not a subtype of ...`. The function
  holding the reference now stays a regular compiled function; its edits need a rebuild.

- **Long generated class names no longer fail the build with `File name too long`.** Classes a
  cross-module inline function generates can have names past the 255-byte file-name limit, which
  failed `package<Variant>InterpAssets` or `compress<Variant>Assets`. Names over 200 bytes are now
  shortened with a hash when packaged; shorter ones keep their name.

- **`allWarningsAsErrors` builds no longer fail on HotSwan's `SKIPPED` lines.** A declaration HotSwan
  leaves native (a generic function, for example) keeps working and only its edits need a full build,
  so the line is now reported at `INFO` (`--info`). It is still written to `skipped-patterns.json`,
  and the IDE still names it when you edit that file.

### In the IDE

- **The IDE plugin reads module paths from your Gradle sync.** A module registered under a name that
  differs from its folder (a settings helper like `includeModule("feature/a")` that registers
  `:feature-a`) made hot reload run `:feature/a:hotReloadDebug` and fail with `project 'feature/a'
  not found`. The IDE now uses the Gradle path from the last sync; before a first sync it still reads
  `settings.gradle`, and no longer turns a folder name such as `feature/a` into a project path.

- **The IDE reloads Android KMP libraries and modules that get HotSwan from a convention plugin.** An
  edit in a module the IDE could not match to an app module (an app or HotSwan applied through a
  precompiled convention plugin, or a library reached only by the app's propagation) failed with "no
  hot-reload-enabled Gradle module", and an Android KMP library was sent to a `hotReloadDebug` it does
  not have. Where the build scripts do not say, the IDE now asks Gradle once and routes the edit through
  your app module. Asking Gradle for a library's `hotReloadMain` together with tasks that are not
  debug work now fails with the reason and the command that works, instead of "task not found".

### iOS

- **iOS: switching Kotlin versions no longer breaks the instant reload until a clean.** The reload
  caches built by the previous Kotlin/Native compiler were reused and crashed the new one. They are now
  rebuilt after a switch, and once after updating HotSwan (older caches do not record their compiler).

### Changed

- **A reload gathers your modules through Gradle's dependency resolution.** The changed classes of the
  modules your app loads now reach a reload the way Gradle passes any output between modules, chosen
  with your app's own build type and flavors. Nothing changes in your build files, and an Android
  reload no longer resolves your app's classpath while Gradle plans the build.

- **`strictManifestLint` is deprecated.** It never had an effect, because no build runs the manifest
  check it configures. Setting it now produces a deprecation warning; it will be removed in a future
  major version.

- **`hotswan.native=full` is no longer accepted.** The experimental native interpreter does not load
  method arguments yet, so it must never be authoritative. The value now leaves it off and logs a
  warning; `shadow` still works for parity checks.

## 2.3.0

HotSwan is now free and open source under the Apache License 2.0.

- **No licence, trial or subscription any more.** The licence check is gone, and the IDE plugin no
  longer contacts any server.

- **Works with the Gradle plugin versions already published, 2.0.0 to 2.2.0.** The IDE still sends the
  session argument those versions expect, so you can update the IDE plugin first.

- **If an older Gradle plugin still refuses a reload,** the IDE says so and tells you to update
  `com.github.skydoves.compose.hotswan.compiler` to 2.3.0 or newer, sync Gradle, and run the app once.

- **Packaged Compose Desktop apps run your plain classes.** The JVM target is instrumented only in
  builds that run the app (Run in the IDE, `run`, `jvmRun`) or run a HotSwan task; packaging,
  publishing, `build`, `jar` and tests compile it plain, so a packaged app opens no reload port. The
  HotSwan runtime library stays on its classpath, inactive. With 2.2.0 a packaged app crashed at
  launch with `NoClassDefFoundError: sun/misc/Unsafe`, or, with `jdk.unsupported` added, kept the
  reload port `127.0.0.1:8621` open. A development build whose task depends on packaging or publishing
  is now refused, and a build that runs the app but compiles it without HotSwan, such as
  `./gradlew build run`, warns that saves will not reach that app.

- **The IDE's local bridge now requires a token.** The MCP server reads it from
  `.hotswan/bridge.json`, which is written with owner-only permissions on file systems that support
  them, and the Palette page gets its own narrower token through its URL. Requests without a token,
  or addressed to another host or from another web page, are refused, Palette edits stay inside the
  project, and Palette serves only the screenshots it registered. After updating, restart your AI
  tool so it launches the bundled MCP server, or copy the MCP configuration again from HotSwan
  settings.

- **Compose Multiplatform 1.12.** The Gradle plugin no longer warns about 1.12.x. An iOS app on
  1.12.0 reloads on the simulator through the instant path, the iOS runtime passes its host test
  suites against 1.12.0 on both Kotlin lines, and a Compose Desktop app on 1.12.0 reloads. On 1.12
  the iOS delta tier, which structural edits use, can turn itself off: Kotlin/Native cannot build its
  per-library cache for some libraries of that generation (`lifecycle-viewmodel-compose` 2.11,
  `navigationevent-compose` 1.1 and HotSwan's own Compose runtime fail with `No inline function
  reference` for `DisposableEffectScope.onDispose`). The build says so when that happens, and those
  edits take the full warm restart.
  The iOS runtime still compiles against 1.11.0 with Compose as a compile-only dependency, so apps on
  1.11 keep linking.

- **HotSwan is built with Kotlin 2.4.21.** Projects on Kotlin 2.3.21 or newer keep working, and the iOS
  runtime is still published for both the 2.3 and 2.4 lines.

- **The IDE plugin is verified on IntelliJ IDEA 2026.3 and Android Studio Rabbit (2026.2).** Its code
  now targets the Kotlin runtime of the oldest supported IDE (2.1), whose coroutine classes every IDE
  serves to plugins, instead of a newer one.

## 2.2.0

Most of this release is Android: structural saves spend far less time in HotSwan, keep more of your
state and end amber far less often, and several stale screens and crashes are fixed. It also fixes two
2.1.0 problems: a release crash with an Android KMP library and an iOS simulator link failure.

### Upgrading

- **Run your app once after upgrading, before your first save.** 2.2.0 compiles your code differently
  from 2.1.0, and a structural save into an app another HotSwan version built would push thousands of
  classes into it, enough to run the app out of memory. On Android and Compose Desktop that save is now
  refused before anything is applied, after an upgrade or a downgrade, with a message saying to run the
  app once. Literal edits and the iOS simulator are not checked.

### Fixed

- **Release builds no longer crash at launch when the app uses an Android KMP library.** In 2.1.0 a
  `com.android.kotlin.multiplatform.library` module got HotSwan in release builds too, even with
  `debugOnly`, and the APK carried HotSwan's runtime and plain copies of your classes outside R8. It now
  gets HotSwan only in builds that do nothing but debug work, so install with Run or `installDebug`:
  `assemble` leaves it out and warns. Android Studio's "Profile with low overhead" crashed every HotSwan
  app too; a profileable build now leaves your code uninstrumented.

- **The iOS simulator build links again when a remembered lambda declares its own `by` delegate**, such
  as `LazyColumn` content that captures a value and holds `item { var x by remember { ... } }`. 2.1.0
  failed `linkDebugFrameworkIosSimulatorArm64` with "A use of uninitialized variable VAR
  PROPERTY_DELEGATE". Remove the `hotswanIosMemoEveryCapture=false` workaround from `gradle.properties`:
  it is no longer needed, and it turns off parts of the instant path.

### Android

- **A structural save that edits composable bodies spends far less time in HotSwan.** After a
  composable's first such save, HotSwan re-runs only the composables that ran its code, not the whole
  tree, and confirms the result sooner. An infinite animation no longer holds up a save, and Compose
  Desktop gets the same changes.

- **A value edit that takes the structural reload no longer rebuilds every visible item of a
  `LazyColumn`.** An edit that changed the value's length (`8.dp` to `20.dp`) moved Compose's group
  keys, so every visible item started over with its `remember` state and animations, and a `key(x) { }`
  block did the same. These edits now keep the groups.

- **Far fewer saves end amber when your edit fully applied.** The first save after each app start no
  longer re-sends hundreds of unedited classes and ends in `partial ... rebuild + reinstall to apply`,
  which a reinstall never fixed. An enum that only moved down its file, a note naming Compose's
  `ComposableSingletons`, and a save that rebuilt some groups no longer report `partial`.

- **More of your state survives a structural edit.** Adding or removing a call in a composable around a
  screen's `rememberSaveable` state (typed text, a selected tab) no longer resets it. Removing a call in
  a lazy list's `itemsIndexed { }` item no longer scrolls the list back to its first item or closes an
  open detail pane, and a later save no longer puts a list back where it was during an earlier one. A
  screen with no `rememberSaveable` of its own still loses its scroll position on such an edit.

- **Fewer crashes.** None of these crash the app any more: changing a `rememberSaveable` state's type
  (`mutableStateOf("abc")` to `mutableIntStateOf(7)`, which now starts that state over), a save that
  changes top-level values in a file whose code runs every frame, adding a `launch { }` above a running
  ViewModel coroutine, and deleting a lambda above another under `-Xlambdas=class`. Two same-named
  functions in one class (a `suspend` overload beside a regular one) no longer mix up their code, which
  could throw `NoSuchMethodError` even before a save.

- **Fewer edits said "applied" over an unchanged screen.** An edited `LaunchedEffect` or
  `DisposableEffect` now restarts when the same save changes structure elsewhere, and runs once, not
  twice, after a key and body edit. A top-level function edited to return `Color` instead of `DpSize` no
  longer runs its old body, a `remember { }` with edited template text re-runs, and a value edit in a
  file with a `@Preview` no longer stays off screen in a fully compiled app.

- **A save into an app that does not answer fails in seconds, with the remedy.** A save into an app
  Android had frozen (behind a sleeping screen, say) sent the whole module and failed minutes later; it
  now stops in about 14 s, before sending anything, and says to unlock the device and bring the app to
  the foreground. Messages no longer claim a restart or a kept `remember` state that did not happen, or
  an unchanged screen that changed, and name your file, not a library's, for a re-nesting edit.

### iOS

- **An edited effect runs after an instant reload.** A save that changed only a `LaunchedEffect` or
  `DisposableEffect` block reported success and left the old block running. The edited effect now
  restarts with its new body while the effects beside it keep running, and a value inside an effect
  block takes the structural reload. A few effects run once more when their composable first takes the
  instant path; `hotswanIosEffectGroups=false` in `gradle.properties` turns the restart off.

## 2.1.0

Most of this release is the iOS simulator: a structural save compiles only the files you changed, far
more edits skip the native build, and many cases where a reload said "applied" over a stale screen,
lost state or crashed the app are fixed. Every platform gets HotSwan's state in the status bar and a
kept Gradle connection for each save.

### In the IDE

- **HotSwan's state is in the status bar.** A session does not start by itself after an IDE restart,
  and your saves did nothing without saying so. The status bar now shows `HotSwan: stopped`,
  `watching`, `reloading…` or `last save failed`, and the first Kotlin save while HotSwan is stopped
  offers to start it.

- **Each save's Gradle build starts through a kept connection, on every platform**, which starts each
  save sooner. It never costs a save: when the connection cannot run a build, the save starts
  `./gradlew` as before. "Launch Gradle through a kept connection (faster start)" in Settings → Tools →
  Compose HotSwan turns it off.

### Fixed

- **A project inside a folder named `src` could have every save ignored.** The watcher read the path
  on disk instead of the path inside your project. A project under a folder named `res`, and a sibling
  folder whose name starts with your project's, were misread the same way.

- **Your saves are no longer dropped while an AI tool reloads through the MCP server.** Only the files
  the tool named are skipped now. A save that is dropped, left in a queue, or ends with no result is
  named in an amber `save watchdog` line with what to do.

- **After a Cancel, the next save no longer starts a second build.** A Cancel pressed before the build
  began no longer applies the edit anyway, and saves queued behind a cancelled reload now run.

- **A literal edit no longer lands on the wrong value** in two files with the same name or after a
  failed compile, and on Android the first literal edit after the app restarts takes the structural
  reload.

- **A second copy of your project no longer turns the literal path off.** With a git worktree or a
  second clone on the same machine, the shared build cache restored the other copy's literal keys into
  this one, and every literal edit of a file both copies have took the structural reload. Only files
  of the build you are running count now.

- **Messages point to Settings → Tools → Compose HotSwan**, where the settings page is.

### iOS

- **A structural save compiles only the files you changed**, in a compiler kept warm between saves,
  against a snapshot of the build on the simulator. It is on by default ("iOS resident saves"); after
  upgrading, build and run the app once from Xcode so it can take its snapshot.

- **Far fewer structural saves end in a full reload**, which also turned the reload delta off until
  the app was relaunched. The IDE now tries the delta whenever the running app can take one, and a save
  that puts a file back to the installed code drops the reloaded code.

- **The first save of a session starts warm**, and a fixed 200 ms pause after each delta and most
  instant pushes is gone. The warm compiler takes about 1.2 to 2.2 GB of memory while it runs and is
  let go after 10 idle minutes.

- **More edits take the instant path**, with no native build: `for` loops, an early `return`, `is`,
  `!is` and `as?`, `when` and `if` as values, `?.let`, event lambdas and nested content that read the
  composable's parameters and state, inline functions taking a lambda, the edited file's private
  declarations, constructors of your own non-generic classes, `rememberSaveable` and `derivedStateOf`,
  and, in a resident save, adding or removing a private composable or a private value built from
  constants when the composables using it are covered.

- **A literal edit reaches code the instant path installed.** That code read its values as constants,
  so a colour or size you tuned right after a structural save reported "patched" while the screen kept
  the old value. It now reads a value of its own file from the patch. A value it cannot take this way
  (one it reads as a constant, one compiled code reads too, or one in code the instant path did not
  replace below an edit in the same file) goes to the structural reload.

- **No more "applied" over a stale screen** after the app was relaunched, when a value you tuned with a
  literal edit was replaced, when one of two same-named private values changed, or when one composable
  was reverted while another was edited.

- **State stays where it belongs.** An inserted `remember`, `if` or remembered call no longer takes its
  neighbour's state or crashes the app, a `remember`ed state whose type changed starts over instead of
  reading the old value, content you pass no longer takes the callee's state, and private composables
  and `rememberCoroutineScope()` keep their state across an edit.

- **A reload the app cannot vouch for is amber, not green**, with the reason. A reload the app took
  back late is retried, a comment-only save is no longer red, a save to a closed app is refused at
  once, and a project whose iOS target comes from a convention plugin no longer reports a reload that
  never happened.

## 2.0.2

A launch crash on Kotlin 2.4, two build fixes, and a round of iOS reload work that removes the long
waits from the start of a session.

### Fixed

- **An app could crash at launch on Kotlin 2.4, before you made a single edit.** A class holding a
  property declared with `by` over a state value would fail during the first composition. The failure
  surfaced somewhere else entirely, usually as a layout error inside Compose, so it read like a bug in
  your own UI code. Reinstalling did not help and no setting avoided it. It is fixed, and nothing in
  your code needs to change.

- **Excluding more than one class pattern now works.** A second pattern used to fail the build.

- **A package named `build` no longer leaves generated files in your source tree.**

### iOS

- **The first save in a file is fast again.** Editing a value such as a colour or a dimension used to
  fall back to a full reload the first time you touched each file.

- **A save no longer queues behind HotSwan's own background work.** When you save while start-up
  warm-up is still running, that work now yields to you immediately instead of holding the build.

- **Start-up warm-up for the slowest step.** Once a simulator is booted, HotSwan prepares the reload
  framework in the background so your first structural reload does not pay the cold cost. It installs
  nothing, it gets out of the way as soon as you save, and it can be turned off.

- **Clearer reporting throughout the iOS path.** Warm-up used to claim it had prepared the compiler
  without checking. Steps that decided to skip did so silently. Each of those now says what it did,
  what it skipped, and what that costs you, so a slow reload is explainable instead of mysterious.

- **A structural save no longer compiles the same module twice.**

## 2.0.1

A patch release led by one user-reported crash, plus new MCP tools and more of your code on the iOS
instant path.

**Fixed: a Compose Desktop crash in DI provider code.** Reported with Metro:

```
java.lang.ClassCastException: class jdk.proxy1.$Proxy7 cannot be cast to
class dev.zacsweers.metrox.viewmodel.MetroViewModelFactory
```

Nothing about Metro is special. The shape is a top-level `object` holding a function that returns an
anonymous `object : SomeAbstractClass()`. HotSwan moved the body to an interpreted sibling, the
anonymous class came to exist only inside the interpreter, and crossing back into your app it was
handed over as a JDK proxy. A proxy can only implement interfaces, so any supertype that is a real
class fails the cast. It affected **Compose Desktop and plain JVM modules**; Android was not affected.
Covers anonymous `object : AbstractBase()`, DI provider bodies across Metro/Dagger/Hilt/Koin/Circuit,
and Compose `Modifier.Node` factories, with no per-project exclusion and no annotation to discover.

**Fixed: `@HotPathArt` on a function did nothing.** It is declared `@Target(CLASS, FUNCTION)`, but only
the class position was ever read, so annotating a method compiled fine and changed nothing. It is now
honoured.

**Fixed: HotSwan said "Using 2 device(s)" and reloaded one.** The Android leg reaches one device per
save. Selecting several never said so, and the result line carried no serial. It now names the device
that receives the reload and the ones that do not, once per situation rather than once per save, and
says outright that Compose Desktop and every selected iOS simulator do reload together.

**Fixed: snapshots were invisible to a session that never opened the tool window.** An AI tool driving
HotSwan over MCP saw an empty list with metadata sitting on disk, and ids restarted from 1.

**New MCP tools.** `hotswan_get_device_logs` reads your application's own log, where stack traces
live. On Android it scopes to the app's pid and widens with a named note when the process is gone,
which is exactly the case after a crash. `hotswan_list_snapshots` says which recorded snapshot ids
`hotswan_screen_delta` will actually accept. A reload now names the snapshot id it captured and renders
the evidence the literal fast path records.

**iOS simulator: more of your code rides the instant path.** An extension property on an object, such
as `Icons.Filled.X`, and `repeat(n) { … }` now convert.

**A transport diagnostic for iOS on a physical device.** `hotswanIosDeviceProbe` reports whether a USB
transport carries a connection to a HotSwan reload server running inside an app on an attached iPhone.
It reloads nothing and is wired into no reload path. If you have a development-provisioned iPhone and
run it, please share the result in an issue.

## 2.0.0

HotSwan ships its own **interpreter engine inside your app**: new code is *executed* rather than
installed, so a structural edit is routed around the runtime instead of being forced through it. The
virtual machine is never asked to change its mind.

What that buys is a different class of edit. **Add and remove composables, change how a screen branches,
wrap or unwrap layout, split one composable into three, and replace a whole screen with code that looks
nothing like what was there before**, while the process stays alive and your state stays where you left
it. Scroll position, navigation backstack and `remember { }` survive. That is not a value tweak; it is
new structure applied to a running app in place.

### Three platforms, one save

| leg | what a save does |
|---|---|
| **Android** | The edit reaches the running app on a device or emulator, with no reinstall, no `Activity` recreate and no navigation loss. Structural changes included. |
| **iOS simulator** | Edit shared Kotlin and the change appears in the already-running simulator app. No Xcode rebuild, no reinstall, no relaunch. **New in 2.0.** |
| **Compose Desktop (JVM)** | The same save updates the running desktop window, alongside Android if both are attached. The runtime self-bootstraps, so applying the Gradle plugin is the setup; an explicit `installInterpreterBaselineDesktop()` in `main()` stays recommended and is install-if-absent. |

Multiplatform bugs live in the gap between targets, which is why the legs share one engine and one save
rather than one pipeline each.

### An MCP server for AI tools

HotSwan exposes the reload pipeline over an **MCP server**, so an AI coding tool can drive it directly:
reload, screenshot, read the layout and semantics of what is actually on screen, and act on it. You
watch the tool rewrite a screen and the device updates as it works.

### Scope

On iOS the target is the simulator; real devices are not supported. On Android, hot reload is a
debug-build tool, so your release configuration is left alone.

### Compose hot reload on the iOS simulator

- **Edit shared Compose, see it on the running simulator app.** Kotlin/Native is a closed world with no
  in-place code swap, so the leg has three paths and picks one per save: an **instant** op-stream
  pushed over a socket into the live process, a **reload delta** (one small `dlopen`-able image
  installed into the live composition), and a **full** Kotlin/Native warm restart that relinks the
  framework and re-seeds the composition from disk. The first two keep the process and the composition;
  the third keeps the process and restores saveable state from a file.
- **Applying the Gradle plugin is the entire setup: there is no Swift line and no extra dependency.**
  For a module with iOS targets the plugin adds and `export`s the iOS runtime on your framework,
  IR-wraps your `ComposeUIViewController { … }` entry so saveable state survives, IR-hosts that entry in
  the reload container that polls for and swaps in a delivered image, and registers the reload task. Your
  `main.ios.kt` and your Swift stay HotSwan-free. The one contract is that the entry must be a
  **top-level, zero-argument function returning a `UIViewController`**: a reload re-invokes it inside a
  second Kotlin/Native image, and Swift-supplied arguments live in the first image and cannot cross. That
  shape is detected and refused by name rather than reloaded wrongly.
- **Booted simulators are first-class reload targets in the IDE.** They appear in the HotSwan tool
  window as `iossim:<UDID>` beside your adb devices and the Desktop entry, with the bundle id
  auto-detected from your `.xcodeproj`. Selecting a simulator and a device reloads both from one save.

### The two fast paths are the default, and the fast phase lasts a session

- **The reload delta is on by default on the simulator, and there is nothing to switch on.** A
  structural edit the socket cannot carry ships as a small dynamic image the running app `dlopen`s:
  same PID, no relink, no warm restart, so scroll position, the selected tab and the navigation stack
  survive, and the composition is left untouched instead of rebuilt from saved state.
- **The first save of a session no longer has to be a full reload.** The instant path's baseline used to
  be seeded only by a full delivery, so every session began by paying one warm restart. The baseline is
  now seeded from the manifest of the build the simulator already has installed, and only when that
  manifest provably belongs to the installed build: a stale snapshot is refused and the save takes the
  full leg, which is the safe direction.
- **A session's fast phase lasts across saves**, instead of ending after the first one.
- **Leaf modules can ride a delta.** A leaf UI module's klib closure is incomplete on its own, so
  `konanc` could not cache it and every leaf edit took the full leg. The topology is now borrowed from
  the module that owns the app.

### The instant path pushes data, not code

- **A covered edit crosses as a small op-stream frame.** There is no link, no new image and no restart;
  the interpreter runs the edited body in the live process. Everything outside the covered set is
  refused **by name** and takes a slower path rather than being applied wrongly.
- **Inline literals patch in place.** A `Color(0x…)`, a `.dp`, a text or a `fontSize` edit is pushed
  as a literal patch and applied without a Gradle recompile or a composition swap, the iOS mirror of
  the Android literal fast path.
- **The op-stream producer covers everyday Compose, not demo-shaped code.** Conditionals and `when`,
  collection loops, `by remember` and keyed `remember(k1..kn)`, capturing and scoped-content lambdas,
  `animate*AsState` and `AnimatedContent`, `stringResource`/`painterResource`, suspend lambdas,
  value-returning composables, multi-content EXITs and composables that take a receiver are all
  expressible.
- **Being covered is necessary, not sufficient, and the app says so.** The op-stream targets functions
  by an id fixed when the installed `.app` was compiled, so an edit that introduces a call the running
  build never registered is declined **on the device, by name, with the op index and the id**, after
  the host gate has passed. Practical reading: the instant path is widest for literal and arithmetic
  edits inside a covered body and narrows as an edit reaches for code the installed app does not already
  call; a rebuild and relaunch widens it again.

### Your state survives an iOS reload

- **Plain serializable `remember { }` survives a warm restart with zero app changes.** A compile-time IR
  pass promotes it to `rememberSaveable`, so a value you never opted into saving still crosses the
  Kotlin/Native world boundary through the on-disk state file. Non-serializable values (a
  `CoroutineScope`, `Job`, `Flow`, `ViewModel`, live handle or lambda) reset, which is Android
  process-death parity rather than an iOS defect, and the compiler emits a per-module census of what it
  refused to promote instead of letting that state vanish silently.
- **Navigation survives the full reload.** The navigation back stack is restored across a full-leg
  warm restart, in the same process.
- **A reload that changes an element type no longer plants the old world's values.** `List` and `Map`
  savers erased their element type, so `mutableStateListOf<String>()` → `mutableStateListOf<Int>()`, the
  kind of edit hot reload exists for, restored `String`s into an `Int` list and threw a
  `ClassCastException` in the caller's frame on the next read, while the map case corrupted state without
  crashing at all. The promotion pass now materialises the element types as compile-time witnesses and
  the saver resets **only that slot** when a payload fails one. A new pass against an old runtime
  degrades to a plain `remember` rather than breaking.

### Two ways an iOS delta could install without rendering, both closed

- **A delta that installed but never rendered is fixed.** An edit inside a `@Composable` content lambda
  (`TopAppBar(title = { … })`, `Card { … }`, `item { … }`) routed to the delta tier, acked
  `delta-installed`, and did not change the screen. Compose builds a capture-free `@Composable` content
  lambda once, so the delta handed a skippable child the base image's identical frozen instance, and
  the child skipped. The delta now **defines the lambda it runs**, copying Compose's own initializer for
  same-module holders, so the reloaded lambda keeps its group and its `remember` state. A plain memoised
  lambda is separately re-initialised exactly once; a same-module holder whose initializer cannot be
  resolved is refused by name and takes the full leg. One behaviour change worth naming: an edit that
  **moves** a lambda's durable key used to fail at `dlopen` and fall back; it now applies, and that
  lambda's subtree's `remember` state resets, strictly less loss than the warm restart it replaces.
- **The host stopped losing deltas the device had already taken.** The ack budget was spent blind, so a
  delta the app had accepted could be discarded and re-run as a full leg.
- **A composable that throws is contained per key** instead of taking the app down, an entry that throws
  during a warm restart is contained rather than crossing the ObjC boundary into `abort()`, and an
  unparseable stream is refused rather than flowed into a handler. A reload that reached no app, or whose
  composition threw, says so. Containment also discards that composable's composed state: a body that
  threw part-way may already have rewritten its own slots, and restoring the compiled body over them is a
  process abort rather than a stale screen. The cost is that composable's own `remember`s, on a path that
  only runs because its reloaded body crashed.
- **An edit that changes a composable's slot shape now lands instead of taking the full reload.** The
  post-settle slot-shape gate used to revert every reload whose own-slot run displaced the compiled
  baseline's, which is what a screen redesign looks like. It now keeps such a reload when Compose
  reports no caught error and the body demonstrably wrote every slot it diverged at, and in that case
  nothing is disposed and no state is lost. This needs androidx Compose runtime **1.11+**, which is
  where `RecomposerInfo.errorState` arrived. On an older Compose the check cannot run, HotSwan treats
  that as "cannot prove safe", and such an edit takes the full reload exactly as before, and it says so
  once per process.
- **The slot-shape gate stopped silently reverting almost every real screen.** It compared the settled
  slot signature against the baseline for equality, but Compose's lambda memoization appends 0 to 2 slots to
  any body taking a lambda argument, so an interpreted body was a strict prefix and was reverted after
  rendering one frame. It compares prefixes now.
- **An early return in a composable no longer has its guard clause deleted from the shipped build.** A
  `?: return` guard could be stripped from the deployed body with no reload involved. Such declarations
  are now refused by name (`EARLY_RETURN_GROUP_EXIT`).

### The runtime ships once per Kotlin line

- **A KLIB records an `abi_version` that a consuming compiler hard-refuses when it is newer than its
  own**, so one artifact cannot serve every consumer. The iOS runtime is published once per Kotlin line:
  the default line built by 2.4.10 (`abi_version=2.4.0`) and a `-kotlin2.3` line built by 2.3.21
  (`abi_version=2.3.0`), and the plugin resolves the coordinate from *your* Kotlin version. You do not
  select it. Kotlin 2.2 and older get a named refusal instead of a broken build.
- **One command publishes every line.** `scripts/publish-ios-runtime-lines.sh` derives each qualifier
  rather than trusting you to type it, and `scripts/ios-runtime-line-parity.sh` fails when a published
  line's contract symbols or `abi_version` do not match its coordinate.

### iOS limitations

- **Simulator only.** `iosArm64` registers a task that answers instead of doing nothing: it never
  reloads and never fails your build, it names the two host-side pieces that are missing (reading the
  port file with `devicectl device copy from`, forwarding the port over usbmuxd with `iproxy`) and prints
  the exact commands, and it says in the message itself that none of it has run against an iPhone.
- **The reload delta needs an embed-and-sign app.** An XCFramework / SwiftPM `binaryTarget` consumer has
  no Embed & Sign phase to attach to, so the delta tier is unavailable there and says so; the instant and
  full paths work normally. A CocoaPods consumer is not detected at all, a known gap.
- **Each warm restart maps memory the process can never unmap** (iOS `dlclose` is a no-op), so a long
  session with many full reloads grows the process.
- **`@Preview` capture and the Compose inspector remain Android-only.** Over MCP the iOS app answers the
  stats, semantics and reload-health requests, screenshots are host-side `simctl`, and an app built
  through the plugin's own entry point registers a semantics provider over Compose's UIKit
  accessibility mirror, so a semantics pull returns a tree instead of `available:false`. Two limits:
  the registration rides `hotSwanComposeUIViewController`, so an app that hand-wraps
  `HotSwanReloadableRoot` instead of using the injected entry still gets the refusal; and the mirror is
  a lossy projection of the semantics tree: screen-reader-focusable nodes only, `text` and
  `contentDescription` fused, ids content-derived, and `click` the only offered action, with everything
  else refused by name rather than answered wrongly.
- **`hotswanRemember(key) { … }` is deprecated.** It was a proof-of-concept entry point that no compiler
  pass ever emitted and that sat outside the guarantees of the automatic promotion path, which already
  carries plain `remember` of serializable shapes with no source change. The deprecation puts that where
  you meet it, at the call site. It still works and is not removed. Structural-edit key loss has no
  supported one-liner today.

### iOS fixes

- **The plugin could not be applied to a project without AGP at all**, and a pure KMP + Compose module
  with no Android target was skipped, which is the module a Compose Multiplatform iOS app keeps its UI in.
- **Under `org.gradle.configureondemand=true` the plugin did nothing and said nothing**; auto-derivation
  was off for every module whose name contains a hyphen; a colliding `-PhotswanIosBaseName` is rejected
  rather than producing a framework the container refuses.
- **Hot reload failed the build on any project with default configuration-cache settings**, and the
  reload feature could break the very build it serves: the default Xcode path had uncaught throws where
  the sibling task named the same exception and skipped.
- **A build that changes nothing no longer pays for the delta topology.** Device and Release builds
  stop paying for a simulator-only cache entirely.
- **Turning iOS off stayed off.** The plugin used to turn it back on again on every save.
- **The fast leg stopped telling you to run the command the IDE was already running**, the dynamic
  framework stopped losing its declared `baseName`, and the bundle id stopped picking the wrong target.

### Android fixes

- **A reload no longer compiles modules your app does not use.** `hotReload<Variant>` used to depend on
  every module in the build that the plugin had reached, so a test-support module, or a second
  application module, became a compile dependency of your reload. A test-support module that does not
  compile on its own made hot reload impossible on an app whose `assembleDebug` is green. The reload now
  compiles exactly the app variant's own resolved dependency closure, and no module the app actually
  uses is lost. `-Photswan.crossModuleScope=all` restores the previous behaviour if you need it.

### Desktop fixes

- **A desktop reload no longer compiles your test-support modules.** `hotswanReload<Jvm>Main` depended
  on every instrumented `jvm()` module in the build, including test-support modules that may not compile
  on their own. A reload now excludes the modules that some module's **test** classpath resolves to and
  no module's **production** classpath does. `-Photswan.crossModuleScope=all` restores the previous
  behaviour.
- **It still reloads a module your app was launched with but does not declare.** On Desktop there is no
  app module to key on, and a conditional dependency gated on the tasks `run` uses is invisible to the
  invocation that reloads, so the exclusion is keyed on the whole build rather than on any one app.
  Such modules stay in the reload, a leaf module still aggregates every sibling, and your application
  module is never excluded, even if another module's tests depend on it. The one cost is that a desktop
  reload now resolves each instrumented module's test classpath; where that cannot be resolved, the
  exclusion simply does less.
