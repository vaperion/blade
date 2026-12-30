package me.vaperion.blade.impl;

import lombok.RequiredArgsConstructor;
import me.vaperion.blade.Blade;
import me.vaperion.blade.annotation.command.Command;
import me.vaperion.blade.command.BladeCommand;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

@SuppressWarnings("unused")
@RequiredArgsConstructor
public class CommandRegistrar {

    private final Blade blade;

    /**
     * Registers instance commands as a batch, rolling back the batch on failure.
     *
     * @return only the commands added by this call
     */
    @NotNull
    public List<BladeCommand> registerCommands(@NotNull Object... instances) {
        blade.platform().checkRegistrationThread();

        List<BladeCommand> added = new ArrayList<>();
        try {
            for (Object instance : instances) {
                registerMethods(instance, instance.getClass(), added);
            }

            if (!added.isEmpty()) {
                blade.platform().triggerBrigadierSync();
            }
            return Collections.unmodifiableList(added);
        } catch (Throwable t) {
            unregisterCommands(added);
            throw t;
        }
    }

    /**
     * Removes the given commands without affecting overloads or later registrations.
     */
    public void unregisterCommands(@NotNull List<BladeCommand> commands) {
        blade.platform().checkRegistrationThread();

        boolean changed = false;
        for (BladeCommand command : commands) {
            changed |= unregisterCommand(command);
        }

        if (changed) {
            blade.platform().triggerBrigadierSync();
        }
    }

    @ApiStatus.Internal
    public void registerClass(@Nullable Object instance,
                              @NotNull Class<?> clazz) {
        blade.platform().checkRegistrationThread();

        try {
            int n = registerMethods(instance, clazz, null);
            if (n > 0) {
                blade.platform().triggerBrigadierSync();

                if (blade.configuration().verbose()) {
                    blade.logger().info("Registered %d command%s in class %s",
                        n, n == 1 ? "" : "s", clazz.getCanonicalName());
                }
            }
        } catch (Throwable t) {
            blade.logger().error(t, "An error occurred while registering %s commands in class %s",
                instance == null ? "static" : "instance", clazz.getCanonicalName());
        }
    }

    private int registerMethods(@Nullable Object instance,
                                @NotNull Class<?> clazz,
                                @Nullable List<BladeCommand> added) {
        // getDeclaredMethods does not guarantee any particular order, so we sort
        // to keep the registration order of overloads (same label, different
        // parameters) deterministic across JVMs.
        Method[] methods = clazz.getDeclaredMethods();
        Arrays.sort(methods, Comparator.comparing(Method::toGenericString));

        int count = 0;
        for (Method method : methods) {
            if (!method.isAnnotationPresent(Command.class) || (instance == null) != Modifier.isStatic(method.getModifiers())) {
                continue;
            }

            if (doRegisterMethod(instance, method, added)) {
                count++;
            }
        }
        return count;
    }

    @ApiStatus.Internal
    public void unregisterClass(@Nullable Object instance,
                                @NotNull Class<?> clazz) {
        blade.platform().checkRegistrationThread();

        try {
            int n = 0;

            for (Method method : clazz.getDeclaredMethods()) {
                if (!method.isAnnotationPresent(Command.class)) continue;
                if ((instance == null) != Modifier.isStatic(method.getModifiers())) continue;

                unregisterMethod(instance, method);
                n++;
            }

            if (n > 0) {
                blade.platform().triggerBrigadierSync();

                if (blade.configuration().verbose()) {
                    blade.logger().info("Unregistered %d command%s in class %s",
                        n, n == 1 ? "" : "s", clazz.getCanonicalName());
                }
            }
        } catch (Throwable t) {
            blade.logger().error(t, "An error occurred while unregistering %s commands in class %s",
                instance == null ? "static" : "instance", clazz.getCanonicalName());
        }
    }

    @ApiStatus.Internal
    public void registerMethod(@Nullable Object instance,
                               @NotNull Method method) {
        blade.platform().checkRegistrationThread();
        doRegisterMethod(instance, method, null);
    }

    private boolean doRegisterMethod(@Nullable Object instance,
                                     @NotNull Method method,
                                     @Nullable List<BladeCommand> added) {
        // Method instances are re-created on every reflective lookup, so compare with equals.
        boolean alreadyRegistered = blade.commands().stream()
            .anyMatch(c -> c.instance() == instance && c.method().equals(method));

        if (alreadyRegistered) {
            if (blade.configuration().verbose()) {
                blade.logger().info("Skipped command method `%s`: it is already registered.",
                    method.getName());
            }

            return false;
        }

        BladeCommand cmd = new BladeCommand(blade, instance, method);

        try {
            if (!blade.configuration().commandRegistrationPredicate().test(cmd)) {
                if (blade.configuration().verbose()) {
                    blade.logger().info("Skipped command `%s`: registration predicate returned false.",
                        cmd.mainLabel());
                }

                return false;
            }
        } catch (Throwable t) {
            if (added != null) {
                throw t;
            }
            blade.logger().error(t, "Skipped command `%s`: registration predicate threw an exception.",
                cmd.mainLabel());

            return false;
        }

        if (added != null) {
            added.add(cmd);
        }
        blade.commands().add(cmd);

        for (String label : cmd.labels()) {
            List<String> path = Arrays.asList(label.split(" "));
            blade.commandTree().addCommand(path, cmd);
            if (added != null && blade.commandTree().root(path.get(0)).container() == null) {
                throw new IllegalStateException("Failed to create command container for " + label);
            }
        }

        return true;
    }

    @ApiStatus.Internal
    public void unregisterMethod(@Nullable Object instance,
                                 @NotNull Method method) {
        blade.platform().checkRegistrationThread();

        // Method instances are re-created on every reflective lookup, so compare with equals.
        blade.commands().stream()
            .filter(c -> c.instance() == instance && c.method().equals(method))
            .findFirst().ifPresent(this::unregisterCommand);
    }

    private boolean unregisterCommand(@NotNull BladeCommand command) {
        if (!blade.commands().remove(command)) {
            return false;
        }

        for (String label : command.labels()) {
            blade.commandTree().removeCommand(Arrays.asList(label.split(" ")), command);
        }
        return true;
    }

    @ApiStatus.Internal
    public void unregisterLabel(@NotNull String label) {
        blade.platform().checkRegistrationThread();

        List<Runnable> calls = new ArrayList<>();

        for (BladeCommand command : blade.commands()) {
            String[] labels = command.labels();

            if (Arrays.stream(labels)
                .noneMatch(a -> a.equalsIgnoreCase(label))) continue;

            calls.add(() -> unregisterMethod(command.instance(), command.method()));
        }

        calls.forEach(Runnable::run);
    }
}
