package me.vaperion.blade.bukkit.container;

import lombok.Getter;
import lombok.Setter;
import me.vaperion.blade.Blade;
import me.vaperion.blade.bukkit.BladeBukkitPlatform;
import me.vaperion.blade.command.BladeCommand;
import me.vaperion.blade.container.Container;
import me.vaperion.blade.container.ContainerCreator;
import me.vaperion.blade.context.Context;
import me.vaperion.blade.context.Sender;
import me.vaperion.blade.exception.BladeParseError;
import me.vaperion.blade.exception.internal.BladeFatalError;
import me.vaperion.blade.exception.internal.BladeImplementationError;
import me.vaperion.blade.exception.internal.BladeInternalError;
import me.vaperion.blade.exception.internal.BladeInvocationError;
import me.vaperion.blade.impl.node.ResolvedCommand;
import me.vaperion.blade.impl.suggestions.SuggestionType;
import me.vaperion.blade.log.BladeLogger;
import me.vaperion.blade.tokenizer.TokenizerError;
import me.vaperion.blade.tokenizer.input.CommandInput;
import me.vaperion.blade.tokenizer.input.InputOption;
import me.vaperion.blade.tree.CommandTreeNode;
import me.vaperion.blade.util.ErrorMessage;
import me.vaperion.blade.util.command.CommandExecutionWrapper;
import me.vaperion.blade.util.command.RichSuggestionsBuilder;
import me.vaperion.blade.util.command.SimpleRichSuggestionsBuilder;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.SimpleCommandMap;
import org.bukkit.plugin.SimplePluginManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.*;

import static me.vaperion.blade.util.BladeHelper.*;

@Getter
public final class BukkitContainer extends Command implements Container {

    public static final ContainerCreator<BukkitContainer> CREATOR = BukkitContainer::new;

    private static final Field COMMAND_MAP, KNOWN_COMMANDS;

    private final String registrationQualifier;

    @Setter
    private Runnable unregisterBrigadier;

    static {
        Field mapField = null, commandsField = null;

        try {
            mapField = SimplePluginManager.class.getDeclaredField("commandMap");
            commandsField = SimpleCommandMap.class.getDeclaredField("knownCommands");

            mapField.setAccessible(true);
            commandsField.setAccessible(true);
        } catch (Throwable t) {
            BladeLogger.DEFAULT.error(t, "Failed to grab commandMap and knownCommands from the plugin manager!");
        }

        COMMAND_MAP = mapField;
        KNOWN_COMMANDS = commandsField;
    }

    private final Blade blade;

    @SuppressWarnings("unchecked")
    private BukkitContainer(@NotNull Blade blade,
                            @NotNull String label) throws Exception {
        super(label, "", "/" + label, new ArrayList<>());

        this.blade = blade;

        SimplePluginManager simplePluginManager = (SimplePluginManager) Bukkit.getServer().getPluginManager();
        SimpleCommandMap simpleCommandMap = (SimpleCommandMap) COMMAND_MAP.get(simplePluginManager);

        boolean override = blade.configuration().overrideCommands();

        if (override) {
            Map<String, Command> knownCommands = (Map<String, Command>) KNOWN_COMMANDS.get(simpleCommandMap);
            Set<Map.Entry<String, Command>> entrySet = knownCommands.entrySet();
            Iterator<Map.Entry<String, Command>> iterator = entrySet.iterator();

            List<String> keysToRemove = new ArrayList<>();

            // Paper 1.21 and above uses a custom HashMap implementation that forwards to Brigadier,
            // and this implementation doesn't support Iterator#remove, so we have to collect and remove.

            while (iterator.hasNext()) {
                Map.Entry<String, Command> entry = iterator.next();
                Command registeredCommand = entry.getValue();

                if (shouldUnregisterConflictingCommand(registeredCommand, label)) {
                    registeredCommand.unregister(simpleCommandMap);
                    keysToRemove.add(entry.getKey());
                }
            }

            keysToRemove.forEach(knownCommands::remove);
        }

        String qualifier = blade.configuration().commandQualifier();
        this.registrationQualifier = qualifier;

        if (!simpleCommandMap.register(qualifier, this)) {
            String context = override
                ? "even after attempting to override existing commands"
                : "another plugin may have already registered it";

            blade.logger().warn(
                "Failed to register command `%s` globally; %s. It will only be available as `%s:%s`.",
                label,
                context,
                qualifier,
                label
            );

            // label already gets overridden by the #register method, but we need to adjust the usage manually
            setUsage("/" + getLabel());
        }
    }

    @NotNull
    public String registrationQualifier() {
        return registrationQualifier;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void unregister() {
        try {
            SimplePluginManager simplePluginManager = (SimplePluginManager) Bukkit.getServer().getPluginManager();
            SimpleCommandMap simpleCommandMap = (SimpleCommandMap) COMMAND_MAP.get(simplePluginManager);

            if (unregisterBrigadier != null) {
                unregisterBrigadier.run();
            }

            Map<String, Command> knownCommands = (Map<String, Command>) KNOWN_COMMANDS.get(simpleCommandMap);
            knownCommands.remove(getName(), this);
            knownCommands.remove(registrationQualifier + ":" + getName(), this);
            this.unregister(simpleCommandMap);
        } catch (Throwable t) {
            blade.logger().error(t, "Failed to unregister command `" + getName() + "`.");
        }
    }

    private boolean shouldUnregisterConflictingCommand(@NotNull Command bukkitCommand,
                                                       @NotNull String label) {
        if (bukkitCommand.getName().equalsIgnoreCase(label)
            || bukkitCommand.getAliases().stream()
            .anyMatch(a -> a.equalsIgnoreCase(label))) {
            if (bukkitCommand instanceof Container) {
                blade.logger().info(
                    "Overriding existing blade command `%s`...",
                    bukkitCommand
                );
            } else {
                blade.logger().info(
                    "Overriding existing command `%s`...",
                    bukkitCommand
                );
            }

            return true;
        }

        return false;
    }

    @Override
    public boolean testPermissionSilent(@NotNull CommandSender sender) {
        // Permission check is done in the execute method, as we don't know the exact command here.
        return true;
    }

    @Override
    public boolean execute(@NotNull CommandSender sender,
                           @NotNull String label,
                           @NotNull String[] args) {
        String commandLine = removeCommandQualifier(
            mergeLabelWithArgs(label, args)
        );

        return execute(sender, commandLine);
    }

    public boolean execute(@NotNull CommandSender sender,
                           @NotNull String commandLine) {
        ResolvedCommand node = blade.nodeResolver().resolve(
            commandLine
        );

        return execute(sender, commandLine, node);
    }

    private boolean execute(@NotNull CommandSender sender,
                            @NotNull String commandLine,
                            @Nullable ResolvedCommand node) {
        if (node == null) {
            wrap(sender).sendMessage(blade.configuration().messages().unknownCommand());

            if (blade.configuration().verbose()) {
                blade.logger().info(
                    "%s tried to execute unknown command: `%s`. This is most likely a bug in Blade, not your plugin. Please report it.",
                    sender.getName(),
                    commandLine
                );
            }

            return false;
        }

        String label = node.matchedLabelOr(
            commandLine.split(" ")[0]
        );

        String[] args = removePrefix(
            commandLine,
            label
        ).split(" ");

        Context context = new Context(
            blade,
            wrap(sender),
            label,
            args
        );

        if (node.isStub() || node.command() == null) {
            sendHelpMessage(sender,
                context,
                node.subcommands(),
                true);
            return true;
        }

        BladeCommand command = Objects.requireNonNull(node.command());

        if (!node.hasPermission(context)) {
            if (!command.hidden()) {
                context.sender().sendMessage(blade.configuration().messages().permissionMessage(command));
                return true;
            }

            ResolvedCommand parent = blade.nodeResolver().resolveParent(label);

            if (parent == null) {
                context.sender().sendMessage(blade.configuration().messages().unknownCommand());
                return true;
            }

            // Any reply of its own would reveal the hidden subcommand, so run the parent
            // instead, just like for a subcommand that doesn't exist.
            return execute(sender, commandLine, parent);
        }

        try {
            Runnable runnable = () -> {
                try {
                    ErrorMessage error = blade.executor().execute(
                        context,
                        node,
                        "/" + commandLine
                    );

                    if (error != null) {
                        switch (error.type()) {
                            case LINES:
                                for (String line : error.lines()) {
                                    context.sender().sendMessage(blade.configuration().messages().error(line));
                                }
                                break;

                            case SHOW_COMMAND_USAGE:
                                if (error.command() != null) {
                                    error.command().usageMessage(context).sendTo(context);
                                    break;
                                }

                                for (BladeCommand overload : node.overloads()) {
                                    // Don't reveal overloads the sender cannot use.
                                    if (!overload.hasPermission(context)) continue;

                                    overload.usageMessage(context).sendTo(context);
                                }
                                break;

                            case SHOW_COMMAND_HELP:
                                CommandTreeNode parent = node.treeNode().parent();

                                List<ResolvedCommand> subcommands = node.subcommands();

                                if (parent != null) {
                                    ResolvedCommand parentCommand = blade.nodeResolver().resolve(parent.label());

                                    if (parentCommand != null) {
                                        subcommands = parentCommand.subcommands();
                                    }
                                }

                                sendHelpMessage(sender, context, subcommands, false);
                                break;
                        }
                    }
                } catch (BladeParseError | BladeFatalError e) {
                    context.sender().sendMessage(blade.configuration().messages().error(e.getMessage()));
                } catch (BladeInvocationError e) {
                    context.sender().sendMessage(blade.configuration().messages().genericError());

                    blade.logger().error(e, "Blade failed to invoke the method for command `%s` executed by %s. This is most likely a bug in your plugin.",
                        label, sender.getName());
                } catch (BladeImplementationError e) {
                    context.sender().sendMessage(blade.configuration().messages().genericError());
                    command.usageMessage(context).sendTo(context);

                    blade.logger().error(e, "An internal error occurred while %s was executing the command `%s`. This is a bug in your plugin.",
                        sender.getName(), label);
                } catch (BladeInternalError e) {
                    context.sender().sendMessage(blade.configuration().messages().genericError());
                    command.usageMessage(context).sendTo(context);

                    blade.logger().error(e, "An internal error occurred while %s was executing the command `%s`. This is a bug in Blade, not your plugin. Please report it.",
                        sender.getName(), label);
                } catch (TokenizerError error) {
                    context.sender().sendMessage(blade.configuration().messages().error(error.formatForChat()));
                    command.usageMessage(context).sendTo(context);

                    if (error.type().shouldLog()) {
                        blade.logger().error(
                            "Failed to parse %s's command input for command `%s`: %s",
                            sender.getName(),
                            label, TokenizerError.generateFancyMessage(error));
                    }
                } catch (Throwable t) {
                    blade.logger().error(t, "An unexpected error occurred while %s was executing the command `%s`.",
                        sender.getName(), label);
                }
            };

            if (command.async()) {
                CommandExecutionWrapper.runAsync(blade, command, runnable);
            } else {
                CommandExecutionWrapper.runSync(blade, command, runnable);
            }

            return true;
        } catch (Throwable t) {
            blade.logger().error(t, "An unexpected error occurred while %s was executing the command `%s`.",
                sender.getName(), label);
        }

        return false;
    }

    @NotNull
    @Override
    public List<String> tabComplete(@NotNull CommandSender sender,
                                    @NotNull String label,
                                    @NotNull String[] args) throws IllegalArgumentException {
        String commandLine = mergeLabelWithArgs(label, args);

        return tabComplete(sender, commandLine, true);
    }

    @NotNull
    public List<String> tabComplete(@NotNull CommandSender sender,
                                    @NotNull String commandLine) throws IllegalArgumentException {
        return tabComplete(sender, commandLine, false);
    }

    @NotNull
    public List<String> tabComplete(@NotNull CommandSender sender,
                                    @NotNull String commandLine,
                                    boolean isBukkitCommand) throws IllegalArgumentException {
        SimpleRichSuggestionsBuilder suggestions = new SimpleRichSuggestionsBuilder(
            removeCommandQualifier(commandLine),
            removeCommandQualifier(commandLine).length()
        );

        tabComplete(sender, commandLine, isBukkitCommand, suggestions);
        return suggestions.build();
    }

    public void tabComplete(@NotNull CommandSender sender,
                            @NotNull String commandLine,
                            @NotNull RichSuggestionsBuilder suggestions) throws IllegalArgumentException {
        tabComplete(sender, commandLine, false, suggestions);
    }

    @NotNull
    private EnumSet<SuggestionType> suggestionTypes(@NotNull String commandLine) {
        String unqualified = removeCommandQualifier(commandLine).trim();
        int space = unqualified.indexOf(' ');
        String root = (space < 0 ? unqualified : unqualified.substring(0, space)).toLowerCase(Locale.ROOT);

        return blade.platformAs(BladeBukkitPlatform.class).brigadierSuggestsSubcommands(root)
            ? EnumSet.of(SuggestionType.ARGUMENTS)
            : EnumSet.allOf(SuggestionType.class);
    }

    public void tabComplete(@NotNull CommandSender sender,
                            @NotNull String commandLine,
                            boolean isBukkitCommand,
                            @NotNull RichSuggestionsBuilder suggestions) throws IllegalArgumentException {
        if (!blade.configuration().tabCompleter().isDefault()) {
            return;
        }

        ResolvedCommand node = blade.nodeResolver().resolve(
            commandLine
        );

        if (node == null) {
            // No main command and not a stub either - not a blade command at all?
            return;
        }

        try {
            EnumSet<SuggestionType> types = suggestionTypes(commandLine);

            if (!node.isStub()) {
                // Found exact command, we can suggest arguments and the subcommands here.

                String[] args = splitSuggestionArguments(removePrefix(
                    removeCommandQualifier(commandLine),
                    node.matchedLabelOr("")
                ));

                Context context = new Context(
                    blade,
                    wrap(sender),
                    node.matchedLabel(),
                    args
                );

                blade.suggestionProvider().suggestNode(
                    context,
                    node,
                    "/" + removeCommandQualifier(commandLine),
                    types,
                    suggestions
                );
                return;
            }

            // Only found command stub - suggest subcommands.

            if (!types.contains(SuggestionType.SUBCOMMANDS)) {
                // Brigadier already shows them.
                return;
            }

            String[] args = splitSuggestionArguments(removeCommandQualifier(commandLine));

            Context context = new Context(
                blade,
                wrap(sender),
                "",
                args
            );

            CommandInput input = new CommandInput(
                blade,
                null,
                "/" + removeCommandQualifier(commandLine)
            );

            if (!isBukkitCommand)
                input.options().add(InputOption.DISALLOW_FLAGS);

            input.tokenize();

            blade.suggestionProvider().suggest(
                context,
                input,
                EnumSet.of(SuggestionType.SUBCOMMANDS),
                suggestions
            );
        } catch (BladeImplementationError e) {
            wrap(sender).sendMessage(blade.configuration().messages().genericError());

            blade.logger().error(e, "An error occurred while %s was tab completing the command `%s`. This is a bug in your plugin.",
                sender.getName(), commandLine);
        } catch (BladeInternalError e) {
            wrap(sender).sendMessage(blade.configuration().messages().genericError());

            blade.logger().error(e, "An error occurred while %s was tab completing the command `%s`. This is a bug in Blade, not your plugin. Please report it.",
                sender.getName(), commandLine);
        } catch (BladeFatalError ex) {
            wrap(sender).sendMessage(blade.configuration().messages().error(ex.getMessage()));
        } catch (TokenizerError ignored) {
            // Incomplete input is normal during tab completion.
        } catch (Throwable t) {
            blade.logger().error(t, "An error occurred while %s was tab completing the command `%s`.",
                sender.getName(), commandLine);
        }
    }

    @NotNull
    private Sender<CommandSender> wrap(@NotNull CommandSender sender) {
        return blade.platformAs(BladeBukkitPlatform.class).wrapSender(sender);
    }

    private void sendHelpMessage(@NotNull CommandSender sender,
                                 @NotNull Context context,
                                 @NotNull List<ResolvedCommand> nodes,
                                 boolean sendUnknownCommandMessage) {
        List<BladeCommand> allCommands = new ArrayList<>();

        nodes.forEach(node ->
            node.collectCommandsInto(allCommands));

        if (allCommands.isEmpty() && sendUnknownCommandMessage) {
            wrap(sender).sendMessage(blade.configuration().messages().unknownCommand());
            return;
        }

        List<Component> lines = blade.configuration().helpGenerator().generate(context, allCommands);

        lines.forEach(context.sender()::sendMessage);
    }

    @Override
    public String toString() {
        return "BukkitContainer{blade=" + blade + ", command=" + getLabel() + '}';
    }
}
