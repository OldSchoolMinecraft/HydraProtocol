# HydraProtocol

A Poseidon (Beta 1.7.3) plugin that gives Hydra clients, such as Oxide, a second connection to the server alongside the normal game connection. Features that vanilla Beta has no packets for use this side channel. The rest of the game is unaffected, and vanilla clients can join and play as usual.

## What it does

When a player logs in with a client that speaks the [Evolutions protocol](https://github.com/retromcorg/Evolutions-Core), the plugin and the client tell each other which features they have. A client that has the Hydra channel, such as Oxide, is then sent a one-time token and the host and port of the side channel. The client opens a TCP connection there and uses the token to identify itself. Voice travels as UDP datagrams where those get through, and over the same TCP connection where they don't; nothing needs setting up on the client for either. Over that channel the plugin handles:

- **Emotes.** A player's emotes are passed on to the players who can see them. You can let every emote through, or allow only specific ones (see below).
- **Pets.** Each client reports where its pet is, and nearby players are told so they can draw it. Pet names go through ChatGuard before anyone else sees them, if ChatGuard is installed.
- **Proximity voice chat.** Voice is relayed to players within a set range, or across the whole world. Admins can mute players, and speaking can be limited to a permission node.
- **Player status.** Other clients are told things like whether a player is on Oxide, and whether the player's classic walking animation should be shown.
- **Player list.** Each client gets the online players with their PermissionsEx prefix and suffix, plus each player's ping.
- **Permissions.** Each client is sent the player's `oxide.*` permission nodes, so it knows which client-side features the player is allowed to use. The plugin checks for changes every few seconds.
- **Server list.** If you turn it on, the server appears in the multiplayer list of every Oxide player while it is running (see [Server list](#server-list)).

Players hidden from someone (vanished, for example) stay hidden: their status, emotes and pet are only sent to players who can see them.

Clients that speak the Evolutions protocol but have no Hydra channel, such as Beta Evolutions, get the player list, their ping, their [client privileges](#client-privileges) and [voice chat](#voice-chat-with-other-clients) with everyone else.

## Requirements

- A Poseidon server running on Java 8
- One open TCP port for the side channel (25569 by default)
- The same port open for UDP, for voice chat. Without it voice still works between Oxide players, over TCP, but a lost packet then holds up the voices after it. Beta Evolutions players need it
- An Oxide client that speaks the Evolutions protocol and channel protocol 2 (see [Client versions](#client-versions))
- Optional: **PermissionsEx**, which provides the permission nodes and the rank prefixes and suffixes in the player list
- Optional: **ChatGuard**, which filters pet names

## Setup

1. Put `HydraProtocol.jar` in `plugins/` and start the server once to create the config.
2. Set `settings.host` to the public address or hostname clients should connect to. Until you do, the channel stays off.
3. Open `settings.port` for TCP and `settings.udp-port` for UDP in your firewall.
4. Run `/hydranet reload` or restart the server.

## Configuration

```yaml
settings:
  host: IP_OR_HOST_HERE        # address clients are told to connect to
  port: 25569                  # TCP
  udp-port: 25569              # UDP, for voice; defaults to port, 0 turns UDP off
  bind-address: 0.0.0.0        # local address to listen on
  token-lifetime-seconds: 60   # how long a client has to open the channel after joining
  permission-refresh-seconds: 5
voice:
  enabled: true
  range: 48                    # in blocks; 0 for the whole world
  max-bitrate: 32000           # 6000 to 64000
  require-permission: false    # if true, players need oxide.voice.speak to be heard
  muted: []
player-list:
  format: "{prefix}{name}{suffix}"  # {prefix}, {suffix}, {name}, {username}; & colour codes work
emotes:
  mode: all                    # or "allowlist"
  allow-builtin: true          # Oxide's own emotes are always allowed in allowlist mode
  allowed: []                  # fingerprints, each optionally followed by a label
evolutions:
  enabled: true                # speak the Evolutions protocol; needed for the channel. Read at startup only
  everyone: [PLAYER_LIST]      # client privileges every player has
server-list:
  enabled: false               # true to show this server in Oxide's multiplayer list
  address: ''                  # what players join by, e.g. play.example.net or play.example.net:25566; blank for settings.host
  name: ''                     # blank for server-name in server.properties
  description: ''
  url: https://micro.os-mc.net/servers/ping
```

An emote's fingerprint is the SHA-256 hash of its clip JSON. You usually don't need to work these out yourself: have someone play the emote, then run `/hydranet emotes allow <player>`.

## Server list

Set `server-list.enabled` to `true` and run `/hydranet reload`, and the server is shown in Oxide's multiplayer list for as long as it runs. It is off by default, so a private server stays private. `/hydranet status` says whether the server is listed, and if not, why.

While it is on, the plugin sends the server's address, game port, name, description, version and player counts to the list once a minute. Players' names are not sent. A server that stops, or turns this off, is gone from the list about three minutes later.

To be listed:

- The address has to point to the machine the server runs on. If its hostname leads somewhere else, such as a proxy, or the host sends outgoing connections from a different IP, the list refuses it.
- The game port has to be reachable from the internet.

## Commands

All commands need op or `hydranet.admin`.

| Command | Description |
| --- | --- |
| `/hydranet reload` | Reload the config and reopen the channel. Connected clients reconnect when they rejoin. |
| `/hydranet status` | Show the channel's state and ports and whether the server is in the server list, then each connected client with its ping, its voice state and whether its voice travels over UDP or TCP. |
| `/hydranet mute <player>` | Mute a player in voice chat. |
| `/hydranet unmute <player>` | Unmute a player. |
| `/hydranet emotes` | Show the emote mode and the allowlist. |
| `/hydranet emotes recent` | List recently played emotes with their fingerprints. |
| `/hydranet emotes allow <player\|hash> [label]` | Allow the emote a player last played, or a fingerprint. |
| `/hydranet emotes deny <hash>` | Remove a fingerprint from the allowlist. |
| `/hydranet emotes mode <all\|allowlist>` | Switch between allowing every emote and only listed ones. |

## Permissions

| Node | Effect |
| --- | --- |
| `hydranet.admin` | Use `/hydranet`. |
| `oxide.pets` | Have a pet that other players can see. Without it, the client doesn't show the player's pet at all. |
| `oxide.special.classicwalk` | Other players see this player's classic walking animation. |
| `oxide.voice.speak` | Be heard in voice chat, when `voice.require-permission` is on. |
| `oxide.emotes.any` | Play any emote, even in allowlist mode. |

Any other node starting with `oxide` is sent to the client as well, and the client decides what it unlocks. Negated nodes (`-oxide.something`) are sent too, so wildcards work the way they do on the server.

## Client privileges

Clients that speak the Evolutions protocol ask the server before they use certain features, such as flight or full brightness. The plugin tells each client what its player may do, and tells it again within a few seconds when that changes. A player has a privilege if one of these is true:

- They have its permission node: `evolutions.client.` and the privilege, for example `evolutions.client.fly`. The full list is in [Evolutions Core](https://github.com/retromcorg/Evolutions-Core).
- It is listed in `evolutions.everyone`.
- The protocol turns it on by default, as it does for `QUICK_MINE`.

`VOIP_CONNECT` and `VOIP_TALK` are the exception: they follow the voice chat settings, not their nodes.

`oxide.staff.flight` gives `FLY` too. Without PermissionsEx, only ops have nodes.

Only one plugin on a server can run the protocol. If another one, such as ECC2, already does, HydraProtocol leaves it alone, says so in the log, and Oxide clients don't open the channel.

## Voice chat with other clients

Beta Evolutions players and Oxide players hear each other. A client without the Hydra channel that has the Evolutions protocol's voice feature is offered a voice relay (version 1 of its voice protocol) on `settings.udp-port`, with a secret code of its own. There is nothing to set up: `voice.enabled`, `voice.range`, `voice.require-permission`, mutes and hidden players count for everyone alike.

Beta Evolutions always fades voices over 128 blocks. The plugin tells it a speaker is further away than they are, in the same direction, so that they are as loud as on Oxide and silent at your range. Voice parties are not supported.

## Client versions

This version of the plugin speaks channel protocol 2. Protocol 1, which ran over TCPModem, is gone, so the plugin and the client have to be updated together: an Oxide build from before the change is never offered the channel and plays on without the features above, as a vanilla client would, until it is updated.

## How the network works

The whole channel runs on one thread (`hydra-net`), however many players are connected. Every message type is a channel, registered once with how its messages must travel:

- **Reliable** messages (emotes, pets, status, permissions) always go over the client's TCP connection.
- **Realtime** messages (voice) go as UDP datagrams once the client has shown that datagrams pass both ways, and over the TCP connection ahead of everything else until then. If datagrams stop passing, both sides go back to TCP by themselves.

A datagram is only accepted if it carries the key its client was given over TCP and comes from the address that client's TCP connection comes from. `/hydranet status` shows which way each player's voice is travelling.

## Building

The plugin needs nothing on the server beyond Poseidon. Evolutions Core 1.1.0 (MIT) is in `libs/`, built from commit 2a87a2e, and goes into the jar. The Gradle wrapper needs JDK 21 to run, but the plugin itself is compiled for Java 8.

```bash
JAVA_HOME=/path/to/jdk-21 ./gradlew build
```

The jar ends up in `build/libs/HydraProtocol.jar`. The tests include golden files under `src/test/resources/golden/`, which record the exact bytes of each message. If you change the protocol on purpose, update them.

---

> [!NOTE]
> AI assistance was used in writing this plugin and its documentation.
