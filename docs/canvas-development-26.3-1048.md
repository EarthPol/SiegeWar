# Canvas Development release pins

The coordinated Canvas Development cutover completed on November 29, 2026 Pacific time. Main and Siege Worker reported healthy native storage and matching custody capabilities on Minecraft 26.3. Lobby, Main and Worker each returned Minecraft protocol `777` through the Velocity host's backend status probes. The public Velocity facade also returned protocol `777`.

## Backends and edge

| Role | Artifact | SHA-256 |
| --- | --- | --- |
| Main and Siege Worker | Canvas `26.3 #1048` launcher, installed as `server.jar` | `ef1ee5685b63a47e3bb3d22bca96cff490e92476fb970877b8c106d334c4c329` |
| Main and Siege Worker | Patched Canvas `versions/26.3/canvas-26.3.jar` required by the storage profile | `0d07aa6128d9a5c41f1c71b5f1721a92cd537bc0fdcdeeb575ad33897c9e1a2e` |
| Lobby | Paper `26.3 #270` launcher | `23a8affe49e26addf19750811901b231af6276eecd0d62de6c665878a2610cb3` |
| Velocity | Velocity `4.3.1 #45` launcher | `0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75` |
| Velocity | ViaVersion `5.12.3` | `f7ee2e4f5bc9fd3fa93f4f5ae7e8a2292eb8adf8a0fbdbffbf880833bb4d7259` |
| Velocity | ViaBackwards `5.12.3` | `181f3aadbd172ddc1819e2114d0c2aeccc640f2f1adf6d92144bfbedf1a96e83` |
| Velocity | `SiegeVelocity.jar` routing plugin with the settled Towny Lobby route | `7f9a3bbd567fb5485b8ad96790ed4b979ee279bf588ac2b26debb64ead149ab1` |

Build provenance and vendor downloads. [Canvas build 1048](https://jenkins.canvasmc.io/job/Canvas/1048/) · [Paper build 270](https://fill-data.papermc.io/v1/objects/23a8affe49e26addf19750811901b231af6276eecd0d62de6c665878a2610cb3/paper-26.3-270.jar) · [Velocity build 45](https://fill-data.papermc.io/v1/objects/0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75/velocity-4.3.1-45.jar) · [ViaVersion 5.12.3](https://github.com/ViaVersion/ViaVersion/releases/tag/5.12.3) · [ViaBackwards 5.12.3](https://github.com/ViaVersion/ViaBackwards/releases/tag/5.12.3)

The routing plugin was built from `f6ffba75a3b2ea9a5a38858b74d4f58b49050089` and installed during a separate Velocity maintenance restart on November 30. The live facade returned protocol `777` after restart. An isolated Velocity #45 test verified `/server lobby` from settled Towny custody, Lobby persistence across custody polls, and resumption of the authoritative source when a custody transfer became pending.

A stock 26.2 client authenticated through live Velocity with ViaBackwards, joined Lobby, and switched to Main. The live network had no active test siege. The Worker inventory and XP round trip and the death-drop check ran on isolated instances of the pinned build. All five death-drop stacks were collected and returned exactly once, including after reconnecting.

## SiegeWar and Main compatibility

The Bridge, Worker, storage agent and coordinator JARs were built from `3cb05e711e416cf32c13755d1d9cb4e9b66b27ef`. The separate development-bot fixture source is recorded at `93f65893931e82288baaf035bce9701354a21563`.

| Installed artifact | Role | SHA-256 |
| --- | --- | --- |
| `SiegeTownyBridge.jar` | Main | `2ec68fcad009e6782a141dd9771b7f307b40edc0735615803b6d5fc8f7052df2` |
| `SiegeRuntime.jar` | Siege Worker | `3ec1010e00c26b1147d2c45d6b148afe1c85f43b1ace57c3b5e6e76ff050d015` |
| `siege-storage-agent.jar` | Main and Siege Worker | `14fda9e68dc1b3a17c69e4cea07f72e77c02dfb8f18944ec7887964ce5ce6823` |
| `siege-coordinator.jar` | Coordinator | `efb7c5670b4b10601c79d08ca4a658b721a04747df4cbe02751f6ee84c56c81d` |
| `SiegeLocalFixture.jar` | Main and Siege Worker development fixtures | `2d56a11003c9f241863d58841000195312db97453d437ef7143a5d22a78ea5ac` |
| `squaremap-paper-mc26.3-1.4.4.jar` | Main | `a7cd30acfb3898ad26fce4f23fcd1e301f4b172e5bd5f96bec01e99cece03e53` |
| Existing Towny `0.103.3.0` | Main | `97d9e741ef8a967564125ad653f86740a4e67db69dc6575ef4c67d2e5b93c719` |
| Existing MapTowny `3.0.0-ALPHA-4` | Main | `7c381ec6304f3d5dace4d4cc71af1bbfd51e0d247896086cb2d393c14edb2806` |
| Existing `EPMCChat.jar` | Main | `ac15db1b199ddbf9cf0537f770611a2a88341aa1a0361806b56c918d15f31587` |
| Existing `SiegeWar-3.7.1.jar` | Main | `36fc8d7cad2dfcc0b38848c9c56ea67ab46a49c49bb1fb77bb27f484f369816c` |

The isolated map compatibility check paired Squaremap with the installed Towny and MapTowny. It verified plugin startup and loopback map HTTP. [Squaremap 1.4.4](https://hangar.papermc.io/jmp/squaremap/versions/1.4.4)

The Main no-lava datapack uses data-pack format `121`. The qualified archive SHA-256 is `fd687ad94176025c7eb67869b0ad4a431e9879c3856ac8a33764d0a56a74b73d` and the installed pack tree digest is `e5ee076c60405d17b9ec86446f2383bf52c43fe84cc97d4d10065bb6200c0662`.

## Startup and reinstall

- Main, Siege Worker, Lobby and Velocity use `ghcr.io/pelican-eggs/yolks:java_25@sha256:3e02ab22091730721d930bc7501e38f8e7736e4dab9bbeec354cf6aa78c801b4`.
- Main and Siege Worker use profile `canvas-26.3-1048`. The `-javaagent` option points to the role plugin's data directory. Set its `dir` argument to `plugins/SiegeTownyBridge/storage-checkpoints-canvas-26.3-1048-region-v2` on Main and `plugins/SiegeRuntime/storage-checkpoints-canvas-26.3-1048-region-v2` on Worker.
- Both roles use world data version `5023`, codec `paper-item-nbt-v1`, and adapters `paper:standard-v1` and `durability:canvas-26.3-1048-region-v2`.
- The Main installer pins the vendor Canvas #1048 launcher and SHA-256 above. The verified installer script SHA-256 is `5f337321ac714efd48ca1525331c549bab4fd3d7696ef9bbc717a25e8b20b024`. Worker uses the operator-staged launcher and paired role bundle, with the shared launcher checksum as its runtime pin.
- Velocity retains modern player forwarding. The ViaVersion fallbacks for Lobby, Main and Siege Worker use protocol `777`.
- A rollback from a converted world requires the coordinated pre-upgrade state for both backends, coordinator and associated storage. Keep the old native checkpoint histories with that recovery point.
