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
    sync-engine: 2a97617bb23cf1b518fa57aa569a69f78c7c36d8
    sync-outbox-worker: 22640a95939d93e858a70b728f814cf82cba93f5
  body_state: 99aac0e6cee84c3bdd08a4a1ce6cc85c26a2f6b217b0fcbe5819d10c2102ab84
---

# Synchronization

SyncEngine coordinates push/pull of tasks and runs the account-level profile lifecycle
feed before the document cycle. SyncOutboxWorker drains the outbox on Android.
