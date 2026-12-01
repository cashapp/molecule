/*
 * Copyright (C) 2021 Square, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
@file:OptIn(ExperimentalStdlibApi::class)

package app.cash.molecule

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.ObserverHandle
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.DeprecationLevel.HIDDEN
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

@Deprecated("", level = HIDDEN) // For binary compatibility.
public fun <T> moleculeFlow(mode: RecompositionMode, body: @Composable () -> T): Flow<T> {
  return moleculeFlow(
    mode = mode,
    snapshotNotifier = defaultSnapshotNotifier(),
    body = body,
  )
}

/**
 * Create a [Flow] which will continually recompose `body` to produce a stream of [T] values
 * when collected.
 *
 * Recomposition requires a frame. With [RecompositionMode.ContextClock], the
 * [MonotonicFrameClock] is taken from the coroutine context and it is the caller's
 * responsibility to provide one, such as the clock built into Android's main
 * `AndroidUiDispatcher` or a custom [BroadcastFrameClock]. With [RecompositionMode.Immediate],
 * Molecule supplies its own clock so recomposition occurs as soon as the state changes. See
 * [RecompositionMode] for details.
 */
public fun <T> moleculeFlow(
  mode: RecompositionMode,
  snapshotNotifier: SnapshotNotifier = defaultSnapshotNotifier(),
  body: @Composable () -> T,
): Flow<T> {
  return when (mode) {
    RecompositionMode.ContextClock -> contextClockFlow(snapshotNotifier, body)
    RecompositionMode.Immediate -> immediateClockFlow(snapshotNotifier, body)
  }
}

private fun <T> contextClockFlow(
  snapshotNotifier: SnapshotNotifier,
  body: @Composable () -> T,
) = channelFlow {
  launchMolecule(
    mode = RecompositionMode.ContextClock,
    snapshotNotifier = snapshotNotifier,
    emitter = {
      trySend(it).getOrThrow()
    },
    body = body,
  )
}

private fun <T> immediateClockFlow(
  snapshotNotifier: SnapshotNotifier,
  body: @Composable () -> T,
): Flow<T> = flow {
  coroutineScope {
    val clock = GatedFrameClock(this, EmptyCoroutineContext)
    val outputBuffer = Channel<T>(1)

    launch(clock, start = UNDISPATCHED) {
      launchMolecule(
        mode = RecompositionMode.ContextClock,
        snapshotNotifier = snapshotNotifier,
        emitter = {
          clock.isRunning = false
          outputBuffer.trySend(it).getOrThrow()
        },
        body = body,
      )
    }

    while (true) {
      val result = outputBuffer.tryReceive()
      // Per `ReceiveChannel.tryReceive` documentation: isFailure means channel is empty.
      val value = if (result.isFailure) {
        clock.isRunning = true
        outputBuffer.receive()
      } else {
        result.getOrThrow()
      }
      emit(value)
    }
    /*
    TODO: Replace the above block with the following once `ReceiveChannel.isEmpty` is stable:

    for (item in outputBuffer) {
      emit(item)
      if (outputBuffer.isEmpty) {
        clock.isRunning = true
      }
    }
     */
  }
}

@Deprecated("", level = HIDDEN) // For binary compatibility.
public fun <T> CoroutineScope.launchMolecule(
  mode: RecompositionMode,
  body: @Composable () -> T,
): StateFlow<T> = launchMolecule(
  mode = mode,
  context = EmptyCoroutineContext,
  body = body,
)

@Deprecated("", level = HIDDEN) // For binary compatibility.
public fun <T> CoroutineScope.launchMolecule(
  mode: RecompositionMode,
  context: CoroutineContext = EmptyCoroutineContext,
  body: @Composable () -> T,
): StateFlow<T> {
  return launchMolecule(
    mode = mode,
    context = context,
    snapshotNotifier = defaultSnapshotNotifier(),
    body = body,
  )
}

/**
 * Launch a coroutine into this [CoroutineScope] which will continually recompose `body`
 * to produce a [StateFlow] stream of [T] values.
 *
 * The first value is produced synchronously while this function is on the stack. Future values
 * are produced when `body` is recomposed, which is driven by the frame behavior specified by
 * [mode]. With [RecompositionMode.ContextClock], the [MonotonicFrameClock] is taken from the
 * coroutine context and it is the caller's responsibility to provide one, such as the clock
 * built into Android's main `AndroidUiDispatcher` or a custom [BroadcastFrameClock]. With
 * [RecompositionMode.Immediate], Molecule supplies its own clock so recomposition occurs as
 * soon as the state changes. See [RecompositionMode] for details.
 *
 * The coroutine context is inherited from the [CoroutineScope].
 * Additional context elements can be specified with [context] argument.
 */
public fun <T> CoroutineScope.launchMolecule(
  mode: RecompositionMode,
  context: CoroutineContext = EmptyCoroutineContext,
  snapshotNotifier: SnapshotNotifier = defaultSnapshotNotifier(),
  body: @Composable () -> T,
): StateFlow<T> {
  var flow: MutableStateFlow<T>? = null

  launchMolecule(
    context = context,
    mode = mode,
    snapshotNotifier = snapshotNotifier,
    emitter = { value ->
      val outputFlow = flow
      if (outputFlow != null) {
        outputFlow.value = value
      } else {
        flow = MutableStateFlow(value)
      }
    },
    body = body,
  )

  return flow!!
}

@Deprecated("", level = HIDDEN) // For binary compatibility.
public fun <T> CoroutineScope.launchMolecule(
  mode: RecompositionMode,
  emitter: (value: T) -> Unit,
  body: @Composable () -> T,
) {
  launchMolecule(
    mode = mode,
    emitter = emitter,
    context = EmptyCoroutineContext,
    body = body,
  )
}

@Deprecated("", level = HIDDEN) // For binary compatibility.
public fun <T> CoroutineScope.launchMolecule(
  mode: RecompositionMode,
  emitter: (value: T) -> Unit,
  context: CoroutineContext = EmptyCoroutineContext,
  body: @Composable () -> T,
) {
  launchMolecule(
    mode = mode,
    emitter = emitter,
    context = context,
    snapshotNotifier = defaultSnapshotNotifier(),
    body = body,
  )
}

/**
 * Launch a coroutine into this [CoroutineScope] which will continually recompose `body`
 * in the optional [context] to invoke [emitter] with each returned [T] value.
 *
 * Recomposition is driven by the frame behavior specified by [mode]. With
 * [RecompositionMode.ContextClock], the [MonotonicFrameClock] is taken from the coroutine
 * context and it is the caller's responsibility to provide one, such as the clock built into
 * Android's main `AndroidUiDispatcher` or a custom [BroadcastFrameClock]. With
 * [RecompositionMode.Immediate], Molecule supplies its own clock so recomposition occurs as
 * soon as the state changes. See [RecompositionMode] for details.
 *
 * [launchMolecule]'s [emitter] is always free-running and will not respect backpressure.
 * Use [moleculeFlow] to create a backpressure-capable flow.
 *
 * The coroutine context is inherited from the [CoroutineScope].
 * Additional context elements can be specified with [context] argument.
 */
public fun <T> CoroutineScope.launchMolecule(
  mode: RecompositionMode,
  emitter: (value: T) -> Unit,
  context: CoroutineContext = EmptyCoroutineContext,
  snapshotNotifier: SnapshotNotifier = defaultSnapshotNotifier(),
  body: @Composable () -> T,
) {
  val clockContext = when (mode) {
    RecompositionMode.ContextClock -> EmptyCoroutineContext
    RecompositionMode.Immediate -> GatedFrameClock(this, context)
  }
  val finalContext = coroutineContext + context + clockContext

  val recomposer = Recomposer(finalContext)
  val composition = Composition(UnitApplier, recomposer)

  var snapshotHandle: ObserverHandle? = null
  // Startup and the recomposer coroutine both complete this job when they finish. Only the first
  // call succeeds, so the side that finishes last sees `false` and disposes.
  val firstToFinish = Job()
  launch(finalContext, start = UNDISPATCHED) {
    try {
      recomposer.runRecomposeAndApplyChanges()
    } finally {
      // Stop effects, including when the recomposer failed before it started.
      recomposer.cancel()
      if (!firstToFinish.complete()) {
        disposeMolecule(composition, snapshotHandle)
      }
    }
  }

  try {
    when (snapshotNotifier) {
      SnapshotNotifier.External -> {}

      SnapshotNotifier.WhileActive -> {
        var applyScheduled = false
        snapshotHandle = Snapshot.registerGlobalWriteObserver {
          if (!applyScheduled) {
            applyScheduled = true
            launch(finalContext) {
              val dispatcher = finalContext[CoroutineDispatcher]
              if (dispatcher != null && !dispatcher.isDispatchNeeded(finalContext)) {
                // Yield to avoid running sendApplyNotifications inline when using immediate
                // dispatchers (such as Dispatchers.Main.immediate). Running inline from within the
                // snapshot write observer can cause a lock inversion deadlock while Compose holds
                // the global snapshot lock (#794).
                yield()
              }
              applyScheduled = false
              Snapshot.sendApplyNotifications()
            }
          }
        }
      }
    }

    composition.setContent {
      emitter(body())
    }
  } catch (t: Throwable) {
    // Stop the recomposer so that it disposes the composition and the snapshot observer.
    recomposer.cancel()
    throw t
  } finally {
    if (!firstToFinish.complete()) {
      disposeMolecule(composition, snapshotHandle)
    }
  }
}

private fun disposeMolecule(composition: Composition, snapshotHandle: ObserverHandle?) {
  try {
    composition.dispose()
  } finally {
    snapshotHandle?.dispose()
  }
}

private object UnitApplier : AbstractApplier<Unit>(Unit) {
  override fun insertBottomUp(index: Int, instance: Unit) {}
  override fun insertTopDown(index: Int, instance: Unit) {}
  override fun move(from: Int, to: Int, count: Int) {}
  override fun remove(index: Int, count: Int) {}
  override fun onClear() {}
}
