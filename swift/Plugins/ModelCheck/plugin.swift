import PackagePlugin

/// Runs model.sh before every build of the board, so the lease model is checked without anyone asking.
@main
struct ModelCheck: BuildToolPlugin {
    func createBuildCommands(context: PluginContext, target: Target) throws -> [Command] {
        [.prebuildCommand(
            displayName: "Checking the lease model",
            executable: Path("/bin/sh"),
            arguments: [context.package.directory.appending("model.sh").string],
            outputFilesDirectory: context.pluginWorkDirectory)]
    }
}
