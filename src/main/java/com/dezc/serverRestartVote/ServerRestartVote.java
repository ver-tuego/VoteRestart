package com.dezc.serverRestartVote;

import com.google.inject.Inject;
import net.kyori.adventure.identity.Identity;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.apache.logging.log4j.Logger;
import org.spongepowered.api.Server;
import org.spongepowered.api.command.Command;
import org.spongepowered.api.command.CommandResult;
import org.spongepowered.api.command.exception.CommandException;
import org.spongepowered.api.command.parameter.CommandContext;
import org.spongepowered.api.command.parameter.Parameter;
import org.spongepowered.api.entity.living.player.server.ServerPlayer;
import org.spongepowered.api.event.Listener;
import org.spongepowered.api.event.lifecycle.ConstructPluginEvent;
import org.spongepowered.api.event.lifecycle.RegisterCommandEvent;
import org.spongepowered.api.event.lifecycle.StartingEngineEvent;
import org.spongepowered.api.event.lifecycle.StoppingEngineEvent;
import org.spongepowered.api.scheduler.ScheduledTask;
import org.spongepowered.api.scheduler.Task;
import org.spongepowered.plugin.PluginContainer;
import org.spongepowered.plugin.builtin.jvm.Plugin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Plugin("server-restart-vote")
public class ServerRestartVote {

    private static final int VOTE_DURATION_SECONDS = 30;
    private static final double RESTART_THRESHOLD = 0.51;
    private static final Component CHAT_PREFIX = Component.text("[!]", NamedTextColor.GOLD)
        .append(Component.space());

    private final PluginContainer container;
    private final Logger logger;
    private final Map<UUID, Boolean> votes = new HashMap<>();

    private Server server;
    private Set<UUID> eligibleVoters = new HashSet<>();
    private ScheduledTask voteTimeoutTask;
    private boolean voteInProgress;

    @Inject
    ServerRestartVote(final PluginContainer container, final Logger logger) {
        this.container = container;
        this.logger = logger;
    }

    @Listener
    public void onConstructPlugin(final ConstructPluginEvent event) {
        this.logger.info("Инициализация server-restart-vote");
    }

    @Listener
    public void onServerStarting(final StartingEngineEvent<Server> event) {
        this.server = event.engine();
    }

    @Listener
    public void onServerStopping(final StoppingEngineEvent<Server> event) {
        synchronized (this) {
            this.cancelVoteTimer();
            this.voteInProgress = false;
            this.votes.clear();
            this.eligibleVoters.clear();
            this.server = null;
        }
    }

    @Listener
    public void onRegisterCommands(final RegisterCommandEvent<Command.Parameterized> event) {
        final Parameter.Value<String> voteChoiceParam = Parameter.string().key("choice").build();

        final Command.Parameterized startVoteCommand = Command.builder()
            .executor(this::startVote)
            .build();

        final Command.Parameterized voteCommand = Command.builder()
            .addParameter(voteChoiceParam)
            .executor(ctx -> this.castVote(ctx, voteChoiceParam))
            .build();

        event.register(this.container, startVoteCommand, "restartvote", "rvote");
        event.register(this.container, voteCommand, "vote");
    }

    private synchronized CommandResult startVote(final CommandContext ctx) {
        if (this.server == null) {
            this.sendToContext(ctx, "Сервер еще не готов.", NamedTextColor.RED);
            return CommandResult.success();
        }
        if (this.voteInProgress) {
            this.sendToContext(ctx, "Голосование уже идет.", NamedTextColor.YELLOW);
            return CommandResult.success();
        }

        this.eligibleVoters = this.server.onlinePlayers().stream()
            .map(ServerPlayer::uniqueId)
            .collect(HashSet::new, HashSet::add, HashSet::addAll);
        this.votes.clear();

        if (this.eligibleVoters.isEmpty()) {
            this.sendToContext(ctx, "Нет игроков онлайн для голосования.", NamedTextColor.RED);
            return CommandResult.success();
        }

        this.voteInProgress = true;
        this.voteTimeoutTask = this.server.scheduler().submit(Task.builder()
            .plugin(this.container)
            .delay(VOTE_DURATION_SECONDS, TimeUnit.SECONDS)
            .execute(task -> this.finishVote(false))
            .build());

        this.broadcast(this.prefixed(
            "Начато голосование за рестарт. Таймер: 30 секунд.",
            NamedTextColor.GOLD
        ));
        this.broadcast(this.voteButtonsMessage());
        this.broadcast(this.prefixed(
            "Участников: " + this.eligibleVoters.size(),
            NamedTextColor.GRAY
        ));
        this.sendActionBarToOnlinePlayers(
            "Началось голосование за рестарт сервера",
            NamedTextColor.GOLD
        );
        return CommandResult.success();
    }

    private synchronized CommandResult castVote(final CommandContext ctx, final Parameter.Value<String> voteChoiceParam) {
        if (!this.voteInProgress) {
            this.sendToContext(ctx, "Сейчас нет активного голосования.", NamedTextColor.YELLOW);
            return CommandResult.success();
        }

        final ServerPlayer player = ctx.cause().first(ServerPlayer.class).orElse(null);
        if (player == null) {
            this.sendToContext(ctx, "Голосовать могут только игроки.", NamedTextColor.RED);
            return CommandResult.success();
        }

        if (!this.eligibleVoters.contains(player.uniqueId())) {
            this.sendToContext(ctx, "Вы не участвуете в этом голосовании.", NamedTextColor.RED);
            return CommandResult.success();
        }

        if (this.votes.containsKey(player.uniqueId())) {
            this.sendToContext(ctx, "Вы уже проголосовали.", NamedTextColor.YELLOW);
            return CommandResult.success();
        }

        final String rawChoice = ctx.requireOne(voteChoiceParam).trim().toLowerCase(Locale.ROOT);
        final Boolean vote = this.parseVote(rawChoice);
        if (vote == null) {
            this.sendToContext(ctx, "Используйте: /vote yes или /vote no", NamedTextColor.RED);
            return CommandResult.success();
        }

        this.votes.put(player.uniqueId(), vote);
        this.broadcast(this.prefixed(
            player.name() + " проголосовал. " + this.votes.size() + "/" + this.eligibleVoters.size(),
            NamedTextColor.GRAY
        ));

        if (this.votes.size() == this.eligibleVoters.size()) {
            this.finishVote(true);
        }

        return CommandResult.success();
    }

    private synchronized void finishVote(final boolean allVotedBeforeTimeout) {
        if (!this.voteInProgress) {
            return;
        }

        this.cancelVoteTimer();
        this.voteInProgress = false;

        final int totalCast = this.votes.size();
        final long yesVotes = this.votes.values().stream().filter(Boolean.TRUE::equals).count();
        final int noVotes = totalCast - (int) yesVotes;
        final double yesRatio = totalCast == 0 ? 0.0 : (double) yesVotes / (double) totalCast;
        final double yesPercent = yesRatio * 100.0;

        if (allVotedBeforeTimeout) {
            this.broadcast(this.prefixed(
                "Все участники проголосовали. Завершаем досрочно.",
                NamedTextColor.GREEN
            ));
        } else {
            this.broadcast(this.prefixed(
                "Таймер 30 секунд истек. Считаем только поданные голоса.",
                NamedTextColor.YELLOW
            ));
        }

        this.broadcast(this.prefixed(
            String.format(Locale.US, "Итог: за=%d, против=%d, учтено=%d, за=%.2f%%", yesVotes, noVotes, totalCast, yesPercent),
            NamedTextColor.AQUA
        ));

        if (totalCast > 0 && yesRatio >= RESTART_THRESHOLD) {
            this.broadcast(this.prefixed(
                "Решение принято: 51%+ за. Перезапуск сервера...",
                NamedTextColor.GREEN
            ));
            this.restartServer();
        } else {
            this.broadcast(this.prefixed(
                "Решение не принято: меньше 51% голосов «за».",
                NamedTextColor.RED
            ));
        }
    }

    private void restartServer() {
        if (this.server == null) {
            return;
        }

        try {
            this.server.commandManager().process("restart");
        } catch (final CommandException ex) {
            this.logger.warn("Команда restart недоступна, останавливаю сервер (перезапуск сделает внешний скрипт).", ex);
            this.server.shutdown(Component.text("Голосование прошло. Запрошен рестарт."));
        }
    }

    private void broadcast(final Component message) {
        if (this.server != null) {
            this.server.broadcastAudience().sendMessage(message);
        }
    }

    private Component voteButtonsMessage() {
        final Component yesButton = Component.text("[ЗА]", NamedTextColor.GREEN)
            .clickEvent(ClickEvent.runCommand("/vote yes"))
            .hoverEvent(HoverEvent.showText(Component.text("Нажмите, чтобы голосовать: /vote yes", NamedTextColor.GREEN)));

        final Component noButton = Component.text("[НЕТ]", NamedTextColor.RED)
            .clickEvent(ClickEvent.runCommand("/vote no"))
            .hoverEvent(HoverEvent.showText(Component.text("Нажмите, чтобы голосовать: /vote no", NamedTextColor.RED)));

        return this.prefixed(Component.text("Голосуйте: ", NamedTextColor.AQUA)
            .append(yesButton)
            .append(Component.text(" / ", NamedTextColor.GRAY))
            .append(noButton));
    }

    private void sendToContext(final CommandContext ctx, final String text, final NamedTextColor color) {
        ctx.sendMessage(Identity.nil(), this.prefixed(text, color));
    }

    private Component prefixed(final String text, final NamedTextColor color) {
        return CHAT_PREFIX.append(Component.text(text, color));
    }

    private Component prefixed(final Component body) {
        return CHAT_PREFIX.append(body);
    }

    private void sendActionBarToOnlinePlayers(final String text, final NamedTextColor color) {
        if (this.server == null) {
            return;
        }
        final Component message = Component.text(text, color);
        this.server.onlinePlayers().forEach(player -> player.sendActionBar(message));
    }

    private void cancelVoteTimer() {
        if (this.voteTimeoutTask != null) {
            this.voteTimeoutTask.cancel();
            this.voteTimeoutTask = null;
        }
    }

    private Boolean parseVote(final String rawChoice) {
        return switch (rawChoice) {
            case "yes", "y", "+" -> Boolean.TRUE;
            case "no", "n", "-" -> Boolean.FALSE;
            default -> null;
        };
    }
}
