package net.oldschoolminecraft.hp;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * /hydranet, for operators and holders of {@code hydranet.admin}: {@code reload} the config (which
 * reopens the channel), {@code status} of the channel and each client, {@code mute} or
 * {@code unmute} a player in voice chat, and {@code emotes}: which emotes are passed on
 * ({@link EmotePolicy}).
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
        if (args.length >= 1 && args[0].equalsIgnoreCase("emotes")) return emotes(sender, args);
        return false;
    }

    /**
     * /hydranet emotes: the policy; {@code recent}: the last emotes played, with their
     * fingerprints; {@code allow <player|fingerprint> [label]}: lists the emote that player last
     * played, or a fingerprint; {@code deny <fingerprint>}: takes one off the list;
     * {@code mode <all|allowlist>}.
     */
    private boolean emotes(CommandSender sender, String[] args)
    {
        EmoteRelay relay = plugin.getTracker().emotes();
        EmotePolicy policy = relay.policy();
        String sub = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        switch (sub)
        {
            case "":
                sender.sendMessage(ChatColor.GRAY + "Emotes: " + ChatColor.WHITE + policy.mode()
                        + ChatColor.GRAY + (policy.mode() == EmotePolicy.Mode.ALL ? " (every emote is passed on)"
                        : " (only listed ones" + (policy.allowsBuiltin() ? " and Oxide's own " + EmotePolicy.builtinCount() : "")
                        + " are passed on)") + "; " + policy.allowed().size() + " listed");
                for (Map.Entry<String, String> entry : policy.allowed().entrySet())
                    sender.sendMessage(ChatColor.GRAY + " " + shortHash(entry.getKey()) + " " + ChatColor.WHITE + entry.getValue());
                sender.sendMessage(ChatColor.GRAY + "/hydranet emotes <recent|allow <player|hash> [label]|deny <hash>|mode <all|allowlist>>");
                return true;
            case "recent":
            {
                List<EmoteRelay.Played> recent = relay.recent();
                if (recent.isEmpty()) sender.sendMessage(ChatColor.GRAY + "No emotes played since the channel opened");
                for (EmoteRelay.Played played : recent)
                {
                    String builtin = EmotePolicy.builtinId(played.hash);
                    sender.sendMessage((played.allowed ? ChatColor.GREEN : ChatColor.RED) + played.player + ChatColor.GRAY + ": "
                            + played.id + (builtin != null ? " (Oxide's " + builtin + ")" : "") + " " + ChatColor.WHITE + played.hash);
                }
                return true;
            }
            case "allow":
            {
                if (args.length < 3) return false;
                String hash = args[2].toLowerCase(Locale.ROOT);
                String label = args.length > 3 ? String.join(" ", Arrays.copyOfRange(args, 3, args.length)) : "";
                if (!EmoteHash.looksLikeHash(hash))
                {
                    // A player's name: the emote they played last.
                    EmoteRelay.Played last = null;
                    for (EmoteRelay.Played played : relay.recent())
                        if (played.player.equalsIgnoreCase(args[2]))
                        {
                            last = played;
                            break;
                        }
                    if (last == null)
                    {
                        sender.sendMessage(ChatColor.RED + args[2] + " is neither a fingerprint nor a player who played an emote lately");
                        return true;
                    }
                    hash = last.hash;
                    if (label.isEmpty()) label = last.id + " (from " + last.player + ")";
                }
                plugin.getSync().setEmotePolicy(policy.withAllowed(hash, label));
                sender.sendMessage(ChatColor.GREEN + "Allowed " + shortHash(hash) + (label.isEmpty() ? "" : " " + label)
                        + (policy.mode() == EmotePolicy.Mode.ALL ? ChatColor.YELLOW + " (the mode is all: every emote is passed on anyway)" : ""));
                return true;
            }
            case "deny":
            {
                if (args.length != 3) return false;
                String hash = args[2].toLowerCase(Locale.ROOT);
                if (!policy.allowed().containsKey(hash))
                {
                    sender.sendMessage(ChatColor.YELLOW + "That fingerprint is not listed");
                    return true;
                }
                plugin.getSync().setEmotePolicy(policy.without(hash));
                sender.sendMessage(ChatColor.GREEN + "Took " + shortHash(hash) + " off the list; emotes already playing play on");
                return true;
            }
            case "mode":
            {
                EmotePolicy.Mode mode = args.length == 3 ? EmotePolicy.Mode.parse(args[2]) : null;
                if (mode == null) return false;
                plugin.getSync().setEmotePolicy(policy.withMode(mode));
                sender.sendMessage(ChatColor.GREEN + "Emotes: " + mode);
                return true;
            }
            default:
                return false;
        }
    }

    /** A fingerprint's first sixteen digits, enough to tell them apart in chat. */
    private static String shortHash(String hash)
    {
        return hash.length() > 16 ? hash.substring(0, 16) + "..." : hash;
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
                        + (plugin.getDatagramPort() == 0 ? " (TCP only)" : " (TCP, and UDP port " + plugin.getDatagramPort() + ")")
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
        long dropped = session.realtimeFramesDropped();
        return line + " (" + state + (voice.isListening(session) ? session.usesDatagrams() ? ", over UDP" : ", over TCP" : "")
                + (dropped > 0 ? ", " + dropped + " voice frames dropped" : "") + ")";
    }

    private void mute(CommandSender sender, String name, boolean mute)
    {
        boolean changed = plugin.getSync().setMuted(name, mute);
        sender.sendMessage((changed ? ChatColor.GREEN : ChatColor.YELLOW) + name
                + (mute ? (changed ? " is now muted in voice chat" : " was already muted in voice chat")
                        : (changed ? " may speak in voice chat again" : " was not muted in voice chat")));
    }
}
