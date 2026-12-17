package net.oldschoolminecraft.hp;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;

import java.util.concurrent.TimeUnit;

/**
 * /hydranet, for operators and holders of {@code hydranet.admin}: {@code reload} the config (which
 * reopens the channel), {@code status} of the channel and each client, and {@code mute} or
 * {@code unmute} a player in voice chat.
 */
final class HydraCommand
{
    private final HydraProtocolPlugin plugin;

    HydraCommand(HydraProtocolPlugin plugin)
    {
        this.plugin = plugin;
    }

    /** Runs /hydranet with `args`; false when they are not a use of it, so Bukkit shows the usage. */
    boolean run(CommandSender sender, String[] args)
    {
        if (!sender.isOp() && !sender.hasPermission("hydranet.admin"))
        {
            sender.sendMessage(ChatColor.RED + "No permission");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload"))
        {
            reload(sender);
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("status"))
        {
            status(sender);
            return true;
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("mute") || args[0].equalsIgnoreCase("unmute")))
        {
            mute(sender, args[1], args[0].equalsIgnoreCase("mute"));
            return true;
        }
        return false;
    }

    private void reload(CommandSender sender)
    {
        // Connected clients lose their channel; they get a new one when they rejoin.
        plugin.reloadChannel();
        sender.sendMessage(plugin.isChannelAvailable()
                ? ChatColor.GREEN + "Reloaded config; channel listening on port " + plugin.getAdvertisedPort()
                : ChatColor.YELLOW + "Reloaded config; the channel is disabled (see the console)");
    }

    private void status(CommandSender sender)
    {
        ConnectionTracker tracker = plugin.getTracker();
        sender.sendMessage(ChatColor.GRAY + "Channel: " + (plugin.isChannelAvailable()
                ? ChatColor.GREEN + "listening on " + plugin.getListenerAddress()
                : ChatColor.RED + "disabled")
                + ChatColor.GRAY + ", " + tracker.sessionCount() + " client(s) connected");
        VoiceSettings voice = tracker.voice().settings();
        sender.sendMessage(ChatColor.GRAY + "Voice chat: " + (voice.enabled
                ? ChatColor.GREEN + "on" + ChatColor.GRAY + ", range " + (voice.range == 0 ? "whole world" : voice.range + " blocks")
                        + ", up to " + voice.maxBitrate / 1000 + " kbit/s"
                        + (plugin.getSync().voiceNeedsPermission() ? ", needs " + OxidePermissions.VOICE_SPEAK : "")
                : ChatColor.RED + "off"));
        for (HydraSession session : tracker.sessions())
            sender.sendMessage(ChatColor.GRAY + " " + describe(tracker, session, voice.enabled));
    }

    /** One channel's line in /hydranet status: its player, client, ping and voice chat. */
    private static String describe(ConnectionTracker tracker, HydraSession session, boolean voiceEnabled)
    {
        String name = session.getPlayer().getName();
        int ping = tracker.playerLists().pingOf(name);
        String line = name + ": " + (session.getClient() == null ? "unknown client" : session.getClient())
                + (ping == ChannelProtocol.UNKNOWN_PING ? "" : ", " + ping + " ms");
        if (!voiceEnabled || session.getClient() == null) return line;
        VoiceRelay voice = tracker.voice();
        String state = !voice.isListening(session) ? "voice off"
                : !voice.maySpeak(session) ? "voice on, muted"
                : System.nanoTime() - voice.lastSpokeNanos(session) < TimeUnit.SECONDS.toNanos(1) ? "speaking" : "voice on";
        long dropped = session.voiceFramesDropped();
        return line + " (" + state + (dropped > 0 ? ", " + dropped + " voice frames dropped" : "") + ")";
    }

    private void mute(CommandSender sender, String name, boolean mute)
    {
        boolean changed = plugin.getSync().setMuted(name, mute);
        sender.sendMessage((changed ? ChatColor.GREEN : ChatColor.YELLOW) + name
                + (mute ? (changed ? " is now muted in voice chat" : " was already muted in voice chat")
                        : (changed ? " may speak in voice chat again" : " was not muted in voice chat")));
    }
}
