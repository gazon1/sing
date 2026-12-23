---
type: Architecture
title: Synchronization Architecture
description: Runtime architecture of task synchronization.

canonical_for:
- K-sync-001

sources:
- id: sync-engine
  resource: 
    repo:/shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncEngine.kt
- id: sync-outbox-worker
  resource: 
    repo:/shared/src/androidMain/kotlin/com/singularity/todo/core/sync/work/SyncOutboxWorker.kt
generated:
- by: agent
  source_state:
    sync-engine: bce40895844541694eb5c5ba0786408d9c72cc09
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: 167664fef025d947384bd62aa6f7036ad1fea065c3b39e88768d66f38df9dc24
- by: agent
  source_state:
    sync-engine: b2eaa4b102321bed73ef480ff9b802b35ebd359f
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: bc1533ce7a4840360f53c9828f1ee48f445db80f3a44d0abdf1b4b47ff040523
- by: agent
  source_state:
    sync-engine: ce586e07edefc1777338d6f09eab7ef94d940f2e
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: bc1533ce7a4840360f53c9828f1ee48f445db80f3a44d0abdf1b4b47ff040523
- by: agent
  source_state:
    sync-engine: 10af4f9ab061f1dac829c609bf365b4f8967315f
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: bc1533ce7a4840360f53c9828f1ee48f445db80f3a44d0abdf1b4b47ff040523
verified:
- by: human:maintainer
  source_state:
    sync-engine: bce40895844541694eb5c5ba0786408d9c72cc09
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: 167664fef025d947384bd62aa6f7036ad1fea065c3b39e88768d66f38df9dc24
- by: human:maintainer
  source_state:
    sync-engine: 06109c531ef71c617dec385c8ebebf007c951100
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: 167664fef025d947384bd62aa6f7036ad1fea065c3b39e88768d66f38df9dc24
- by: human:maintainer
  source_state:
    sync-engine: 83107408e4188e0452641d74212c4085ae655946
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: 167664fef025d947384bd62aa6f7036ad1fea065c3b39e88768d66f38df9dc24
- by: human:maintainer
  source_state:
    sync-engine: 2b8771996e94518ce56ee918f48c2df8910c2f5c
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: 167664fef025d947384bd62aa6f7036ad1fea065c3b39e88768d66f38df9dc24
- by: human:maintainer
  source_state:
    sync-engine: a2da0aa2ddab692ecc7b8b38321c4effaffa6157
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: 167664fef025d947384bd62aa6f7036ad1fea065c3b39e88768d66f38df9dc24
- by: human:maintainer
  source_state:
    sync-engine: 83d5f1e272bfaebe99a59e0d23e715a543cd37dd
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: b9667df02e460e061454b2554012dccac5b617b9cf544e595b47626ed4d42d6d
- by: human:maintainer
  source_state:
    sync-engine: 5e1f0fc127eb6fbea92376117419dcd3cdd6b57b
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: b9667df02e460e061454b2554012dccac5b617b9cf544e595b47626ed4d42d6d
- by: human:maintainer
  source_state:
    sync-engine: b2eaa4b102321bed73ef480ff9b802b35ebd359f
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: b9667df02e460e061454b2554012dccac5b617b9cf544e595b47626ed4d42d6d
- by: human:maintainer
  source_state:
    sync-engine: b2eaa4b102321bed73ef480ff9b802b35ebd359f
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: bc1533ce7a4840360f53c9828f1ee48f445db80f3a44d0abdf1b4b47ff040523
- by: human:maintainer
  source_state:
    sync-engine: b51dff5fc484839921989f779634f3cb2fd84206
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: b9667df02e460e061454b2554012dccac5b617b9cf544e595b47626ed4d42d6d
- by: human:maintainer
  source_state:
    sync-engine: fef2e5c5d2d6e42f124a3e8180b11999c050ec6b
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: bc1533ce7a4840360f53c9828f1ee48f445db80f3a44d0abdf1b4b47ff040523
- by: human:maintainer
  source_state:
    sync-engine: ce586e07edefc1777338d6f09eab7ef94d940f2e
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: bc1533ce7a4840360f53c9828f1ee48f445db80f3a44d0abdf1b4b47ff040523
- by: human:maintainer
  source_state:
    sync-engine: 10af4f9ab061f1dac829c609bf365b4f8967315f
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: bc1533ce7a4840360f53c9828f1ee48f445db80f3a44d0abdf1b4b47ff040523
- by: human:maintainer
  source_state:
    sync-engine: a1ef095b64dcc106a58bea341d81f250147fcc42
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: bc1533ce7a4840360f53c9828f1ee48f445db80f3a44d0abdf1b4b47ff040523
---

# Synchronization

SyncEngine coordinates push/pull cycles, capabilities-aware pulls and device registration/heartbeat. SyncOutboxWorker drains the outbox on Android.

The [reliable synchronization specification](../../specs/017-reliable-calendar-sync/spec.md) explains the guarantees and their verification.
