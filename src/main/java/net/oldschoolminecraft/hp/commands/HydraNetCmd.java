package net.oldschoolminecraft.hp.commands;

import net.oldschoolminecraft.hp.HydraProtocol;
import net.oldschoolminecraft.hp.data.EmotePolicy;
import net.oldschoolminecraft.hp.data.VoiceSettings;
import net.oldschoolminecraft.hp.managers.ChannelManager;
import net.oldschoolminecraft.hp.managers.EvolutionsManager;
import net.oldschoolminecraft.hp.managers.ServerListManager;
import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.relay.ConnectionTracker;
import net.oldschoolminecraft.hp.relay.EmoteRelay;
import net.oldschoolminecraft.hp.relay.VoiceRelay;
import net.oldschoolminecraft.hp.util.EmoteHash;
import net.oldschoolminecraft.hp.util.OxidePermissions;
import net.oldschoolminecraft.hp.util.ServerListClient;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * {@code /hydranet reload | status | mute <player> | unmute <player> | emotes ...}
 * Returning false has Bukkit show the usage from plugin.yml.
 */
public class HydraNetCmd implements CommandExecutor
{
    private HydraProtocol plugin;

    public HydraNetCmd(HydraProtocol plugin)
    {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args)
    {
        if (!(sender.hasPermission("hydranet.admin") || sender.isOp()))
        {
            sender.sendMessage(ChatColor.RED + "You don't have permission to use this command!");
            return true;
        }

        if (args.length == 0) return false;

        String subcmd = args[0];

        if (subcmd.equalsIgnoreCase("reload") && args.length == 1)
        {
            reload(sender);
            return true;
        }

        if (subcmd.equalsIgnoreCase("status") && args.length == 1)
        {
            status(sender);
            return true;
        }

        if (subcmd.equalsIgnoreCase("mute") && args.length == 2)
        {
            mute(sender, args[1], true);
            return true;
        }

        if (subcmd.equalsIgnoreCase("unmute") && args.length == 2)
        {
            mute(sender, args[1], false);
            return true;
        }

        if (subcmd.equalsIgnoreCase("emotes"))
            return emotes(sender, args);

        return false;
    }

    // -- /hydranet reload

    private void reload(CommandSender sender)
    {
        ChannelManager channel = plugin.getChannelManager();
        channel.reload();
        plugin.getServerListManager().reload();

        if (channel.isOpen())
            sender.sendMessage(ChatColor.GREEN + "Reloaded config; channel listening on port " + channel.getPort());
        else
            sender.sendMessage(ChatColor.YELLOW + "Reloaded config; the channel is disabled (see the console)");
    }

    // -- /hydranet status

    private void status(CommandSender sender)
    {
        ChannelManager channel = plugin.getChannelManager();
        ConnectionTracker tracker = channel.getTracker();
        VoiceSettings voice = tracker.voice().settings();

        String listening = channel.isOpen()
                ? ChatColor.GREEN + "listening on " + channel.getLocalAddress() + " " + channel.describeTransports()
                : ChatColor.RED + "disabled";
        sender.sendMessage(ChatColor.GRAY + "Channel: " + listening + ChatColor.GRAY + ", " + tracker.sessionCount() + " client(s) connected");

        if (voice.enabled)
        {
            sender.sendMessage(ChatColor.GRAY + "Voice chat: " + ChatColor.GREEN + "on" + ChatColor.GRAY
                    + ", range " + (voice.range == 0 ? "whole world" : voice.range + " blocks")
                    + ", up to " + voice.maxBitrate / 1000 + " kbit/s"
                    + (channel.getSync().voiceNeedsPermission() ? ", needs " + OxidePermissions.VOICE_SPEAK : ""));
        } else {
            sender.sendMessage(ChatColor.GRAY + "Voice chat: " + ChatColor.RED + "off");
        }

        sender.sendMessage(ChatColor.GRAY + "Server list: " + serverList());

        EvolutionsManager evolutions = plugin.getEvolutionsManager();
        sender.sendMessage(ChatColor.GRAY + "Evolutions protocol: " + (evolutions.isAvailable() ? ChatColor.GREEN + "on" : ChatColor.RED + "off"));
        for (String client : evolutions.describeClients()) sender.sendMessage(ChatColor.GRAY + " " + client);
        sender.sendMessage(ChatColor.GRAY + "Channels:");

        for (HydraSession session : tracker.sessions())
            sender.sendMessage(ChatColor.GRAY + " " + describe(tracker, session, voice.enabled));
    }

    private String serverList()
    {
        ServerListManager serverList = plugin.getServerListManager();
        if (!serverList.isEnabled()) return ChatColor.RED + "off";

        ServerListClient.Reply reply = serverList.getLastReply();
        if (reply == null) return ChatColor.YELLOW + "waiting for an answer";
        return reply.listed ? ChatColor.GREEN + "listed as " + reply.detail : ChatColor.RED + "not listed: " + reply.detail;
    }

    /** One client's line: its player, client, ping and voice chat. */
    private String describe(ConnectionTracker tracker, HydraSession session, boolean voiceEnabled)
    {
        String name = session.getPlayer().getName();
        int ping = tracker.playerLists().pingOf(name);

        String line = name + ": " + (session.getClient() == null ? "unknown client" : session.getClient());
        if (ping != ChannelProtocol.UNKNOWN_PING) line += ", " + ping + " ms";
        if (!voiceEnabled || session.getClient() == null) return line;

        VoiceRelay voice = tracker.voice();
        String state = "voice off";
        if (voice.isListening(session))
        {
            state = "voice on";
            if (!voice.maySpeak(session)) state = "voice on, muted";
            else if (System.nanoTime() - voice.lastSpokeNanos(session) < TimeUnit.SECONDS.toNanos(1)) state = "speaking";
            state += session.usesDatagrams() ? ", over UDP" : ", over TCP";
        }

        long dropped = session.realtimeFramesDropped();
        if (dropped > 0) state += ", " + dropped + " voice frames dropped";
        return line + " (" + state + ")";
    }

    // -- /hydranet mute <player>, /hydranet unmute <player>

    private void mute(CommandSender sender, String name, boolean mute)
    {
        boolean changed = plugin.getChannelManager().getSync().setMuted(name, mute);
        plugin.getEvolutionsManager().refreshPrivileges();

        if (mute && changed) sender.sendMessage(ChatColor.GREEN + name + " is now muted in voice chat");
        if (mute && !changed) sender.sendMessage(ChatColor.YELLOW + name + " was already muted in voice chat");
        if (!mute && changed) sender.sendMessage(ChatColor.GREEN + name + " may speak in voice chat again");
        if (!mute && !changed) sender.sendMessage(ChatColor.YELLOW + name + " was not muted in voice chat");
    }

    // -- /hydranet emotes [recent | allow <player|hash> [label] | deny <hash> | mode <all|allowlist>]

    private boolean emotes(CommandSender sender, String[] args)
    {
        if (args.length == 1)
        {
            emotesInfo(sender);
            return true;
        }

        String subcmd = args[1];

        if (subcmd.equalsIgnoreCase("recent"))
        {
            emotesRecent(sender);
            return true;
        }

        if (subcmd.equalsIgnoreCase("allow") && args.length >= 3)
        {
            String label = args.length > 3 ? String.join(" ", Arrays.copyOfRange(args, 3, args.length)) : "";
            emotesAllow(sender, args[2], label);
            return true;
        }

        if (subcmd.equalsIgnoreCase("deny") && args.length == 3)
        {
            emotesDeny(sender, args[2].toLowerCase(Locale.ROOT));
            return true;
        }

        if (subcmd.equalsIgnoreCase("mode") && args.length == 3)
        {
            EmotePolicy.Mode mode = EmotePolicy.Mode.parse(args[2]);
            if (mode == null) return false;

            setPolicy(policy().withMode(mode));
            sender.sendMessage(ChatColor.GREEN + "Emotes: " + mode);
            return true;
        }

        return false;
    }

    /** The mode, and the emotes on the list. */
    private void emotesInfo(CommandSender sender)
    {
        EmotePolicy policy = policy();

        String passedOn = " (every emote is passed on)";
        if (policy.mode() == EmotePolicy.Mode.ALLOWLIST)
            passedOn = " (only listed ones" + (policy.allowsBuiltin() ? " and Oxide's own " + EmotePolicy.builtinCount() : "") + " are passed on)";

        sender.sendMessage(ChatColor.GRAY + "Emotes: " + ChatColor.WHITE + policy.mode() + ChatColor.GRAY + passedOn
                + "; " + policy.allowed().size() + " listed");
        for (Map.Entry<String, String> entry : policy.allowed().entrySet())
            sender.sendMessage(ChatColor.GRAY + " " + shortHash(entry.getKey()) + " " + ChatColor.WHITE + entry.getValue());
        sender.sendMessage(ChatColor.GRAY + "/hydranet emotes <recent|allow <player|hash> [label]|deny <hash>|mode <all|allowlist>>");
    }

    /** The last emotes played, with their fingerprints; green if they were passed on. */
    private void emotesRecent(CommandSender sender)
    {
        List<EmoteRelay.Played> recent = plugin.getChannelManager().getTracker().emotes().recent();
        if (recent.isEmpty())
        {
            sender.sendMessage(ChatColor.GRAY + "No emotes played since the channel opened");
            return;
        }

        for (EmoteRelay.Played played : recent)
        {
            String builtin = EmotePolicy.builtinId(played.hash);
            sender.sendMessage((played.allowed ? ChatColor.GREEN : ChatColor.RED) + played.player + ChatColor.GRAY + ": "
                    + played.id + (builtin != null ? " (Oxide's " + builtin + ")" : "") + " " + ChatColor.WHITE + played.hash);
        }
    }

    /** Lists a fingerprint, or the emote the player called `target` played last. */
    private void emotesAllow(CommandSender sender, String target, String label)
    {
        String hash = target.toLowerCase(Locale.ROOT);

        if (!EmoteHash.looksLikeHash(hash))
        {
            EmoteRelay.Played last = lastPlayedBy(target);
            if (last == null)
            {
                sender.sendMessage(ChatColor.RED + target + " is neither a fingerprint nor a player who played an emote lately");
                return;
            }

            hash = last.hash;
            if (label.isEmpty()) label = last.id + " (from " + last.player + ")";
        }

        EmotePolicy policy = policy();
        setPolicy(policy.withAllowed(hash, label));

        String message = ChatColor.GREEN + "Allowed " + shortHash(hash) + (label.isEmpty() ? "" : " " + label);
        if (policy.mode() == EmotePolicy.Mode.ALL) message += ChatColor.YELLOW + " (the mode is all: every emote is passed on anyway)";
        sender.sendMessage(message);
    }

    private void emotesDeny(CommandSender sender, String hash)
    {
        EmotePolicy policy = policy();
        if (!policy.allowed().containsKey(hash))
        {
            sender.sendMessage(ChatColor.YELLOW + "That fingerprint is not listed");
            return;
        }

        setPolicy(policy.without(hash));
        sender.sendMessage(ChatColor.GREEN + "Took " + shortHash(hash) + " off the list; emotes already playing play on");
    }

    private EmoteRelay.Played lastPlayedBy(String player)
    {
        for (EmoteRelay.Played played : plugin.getChannelManager().getTracker().emotes().recent())
        {
            if (played.player.equalsIgnoreCase(player))
                return played;
        }
        return null;
    }

    private EmotePolicy policy()
    {
        return plugin.getChannelManager().getTracker().emotes().policy();
    }

    /** Puts the policy into effect and into the config. */
    private void setPolicy(EmotePolicy policy)
    {
        plugin.getChannelManager().getSync().setEmotePolicy(policy);
    }

    // a fingerprint's first sixteen digits, enough to tell them apart in chat
    private static String shortHash(String hash)
    {
        return hash.length() > 16 ? hash.substring(0, 16) + "..." : hash;
    }
}
