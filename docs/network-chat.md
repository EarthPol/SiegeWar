# EPMCChat between Towny and siege instances

Towny runs EPMCChat and LuckPerms. SiegeRuntime contains a thin chat endpoint; the worker needs neither EPMCChat, Towny, SQL credentials nor a second Discord connection. SiegeTownyBridge uses EPMCChat's `NetworkChatApi` service. Both endpoints use their existing coordinator credentials, with separate asynchronous chat exchanges every 250 ms.

The coordinator handles HTTP requests on 16 platform threads with a bounded 128-request queue. Durable gameplay writes remain serialized. The worker translates forwarded EPMCChat command clicks to its registered `siegeruntime:` commands, including nested components and command suggestions.

All configured EPMCChat channel types are supported: global, local, town, nation, alliance and private. Custom channel IDs work through `/chat send <id>`. Towny resolves current memberships and alliances, and main-server LuckPerms resolves remote permissions using its static server query context and registered non-operator permission defaults. Worker operator status cannot grant channel access. World/player-specific LuckPerms contexts are not imported from the worker.

The worker supports `/chat` (`channel`, `ch`), `/g` (`general`), `/tc` (`townchat`), `/nc` (`nationchat`), `/lc` (`local`), `/ally` (`alliance`, `alliancechat`), `/trade` (`tr`), `/moderator` (`mod`, `modchat`, `moderatorchat`, `mchat`), `/admin` (`adminchat`), `/chatprefs`, and `/chatignore` (`ignore`). Channel lists, clicks, hover text and completion use main-server state. Selection, subscriptions, focus, ignores and preferences are saved by EPMCChat and follow the player home.

EPMCChat applies its filters, mute permission, cooldowns, duplicate suppression, badges, format and audience rules. Accepted messages enter its existing audit/Discord path once. Discord-origin messages follow each recipient's Discord preference and ignore rules without being relayed back to Discord. Local chat uses the actual world UUID and radius: copied Towny coordinates do not connect different physical worlds.

Remote senders have no live Bukkit Player on Towny. Addons that moderate Paper's local `AsyncChatEvent` should also handle EPMCChat API's cancellable `RemoteChatEvent`, fired on Towny's global scheduler after native EPMCChat checks and before acceptance. The worker still honors earlier chat cancellation. Account linking, badge administration and `/chatadmin` remain on Towny.

Only players with active, committed siege custody can participate. Presence and authority expire after three seconds; custody and assignment epochs are checked in both transport directions. Channels fail closed during outages. Bounded queues, short expiry, acknowledgments and retry IDs prevent indefinite backlog and duplicate acceptance. Expired chat is discarded; it is not stored in the siege ledger or replayed on restart. Backpressure cannot block native Towny chat or inventory handoffs.

`chat.enabled: false` in either bridge/runtime configuration disables its endpoint after restart; the default is true. EPMCChat registers its network service only when LuckPerms is available. No new public port or credential is required.
