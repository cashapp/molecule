/*
 * Copyright (C) 2026 Square, Inc.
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
package app.cash.molecule

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import app.cash.molecule.MoleculeTest.DisposableEffectState
import app.cash.molecule.MoleculeTest.DisposableEffectState.DISPOSED
import app.cash.molecule.MoleculeTest.DisposableEffectState.LAUNCHED
import app.cash.molecule.MoleculeTest.DisposableEffectState.NOT_LAUNCHED
import app.cash.molecule.RecompositionMode.ContextClock
import app.cash.molecule.RecompositionMode.Immediate
import app.cash.molecule.SnapshotNotifier.External
import app.cash.molecule.SnapshotNotifier.WhileActive
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import kotlin.test.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@ExperimentalCoroutinesApi
class MoleculeFlowTest {
  @Test fun items() = runTest {
    val clock = BroadcastFrameClock()
    val values = Channel<Int>(Channel.UNLIMITED)

    val job = launch(clock) {
      moleculeFlow(mode = ContextClock) {
        var count by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) {
          while (true) {
            delay(100)
            count++
          }
        }

        count
      }.collect { values.send(it) }
    }

    assertThat(values.awaitValue()).isEqualTo(0)

    clock.sendFrame(0)
    assertThat(values.tryReceive().isFailure).isTrue()

    advanceTimeBy(99)
    runCurrent()
    clock.sendFrame(0)
    assertThat(values.tryReceive().isFailure).isTrue()

    advanceTimeBy(1)
    runCurrent()
    clock.sendFrame(0)
    assertThat(values.awaitValue()).isEqualTo(1)

    advanceTimeBy(100)
    runCurrent()
    clock.sendFrame(0)
    assertThat(values.awaitValue()).isEqualTo(2)

    job.cancelAndJoin()
  }

  @Test fun errorImmediately() = runTest {
    val clock = BroadcastFrameClock()

    // Use a custom subtype to prevent coroutines from breaking referential equality.
    val runtimeException = object : RuntimeException() {}
    assertFailure {
      withContext(clock) {
        moleculeFlow(mode = ContextClock) {
          throw runtimeException
        }.collect()
      }
    }.isSameInstanceAs(runtimeException)
  }

  @Test fun errorDelayed() = runTest {
    val clock = BroadcastFrameClock()
    val values = Channel<Int>(Channel.UNLIMITED)

    // Use a custom subtype to prevent coroutines from breaking referential equality.
    val runtimeException = object : RuntimeException() {}
    var count by mutableIntStateOf(0)
    val job = launch(clock) {
      val exception = runCatching {
        moleculeFlow(mode = ContextClock) {
          if (count == 1) {
            throw runtimeException
          }
          count
        }.collect {
          values.send(it)
        }
      }.exceptionOrNull()
      assertThat(exception).isSameInstanceAs(runtimeException)
    }

    assertThat(values.awaitValue()).isEqualTo(0)

    count++
    runCurrent()
    clock.sendFrame(0)
    runCurrent()
    // Verify `runRecomposeAndApplyChanges` is no longer active.
    assertThat(job.isCompleted).isTrue()
  }

  @Test fun errorInEffect() = runTest {
    val clock = BroadcastFrameClock()
    val values = Channel<Int>(Channel.UNLIMITED)

    // Use a custom subtype to prevent coroutines from breaking referential equality.
    val runtimeException = object : RuntimeException() {}
    val job = launch(clock) {
      val exception = runCatching {
        moleculeFlow(mode = ContextClock) {
          LaunchedEffect(Unit) {
            delay(50)
            throw runtimeException
          }
          0
        }.collect {
          values.send(it)
        }
      }.exceptionOrNull()
      assertThat(exception).isSameInstanceAs(runtimeException)
    }

    assertThat(values.awaitValue()).isEqualTo(0)

    advanceTimeBy(50)
    runCurrent()
    clock.sendFrame(0)
    runCurrent()
    // Verify `runRecomposeAndApplyChanges` is no longer active.
    assertThat(job.isCompleted).isTrue()
  }

  @Test fun missingFrameClock() = runTest {
    assertFailure {
      moleculeFlow(mode = ContextClock) {
        0
      }.collect()
    }.isInstanceOf<IllegalStateException>()
  }

  @Test fun disposableEffectDisposesWhenScopeIsCancelled() = runTest {
    val clock = BroadcastFrameClock()
    val values = Channel<Int>(Channel.UNLIMITED)
    var state: DisposableEffectState = NOT_LAUNCHED

    val job = launch(clock) {
      moleculeFlow(mode = ContextClock) {
        DisposableEffect(Unit) {
          state = LAUNCHED
          onDispose {
            state = DISPOSED
          }
        }
        0
      }.collect {
        values.send(it)
      }
    }

    assertThat(values.awaitValue()).isEqualTo(0)
    assertThat(state).isEqualTo(LAUNCHED)

    job.cancelAndJoin()
    assertThat(state).isEqualTo(DISPOSED)
  }

  @Test fun snapshotNotifierExternal() = runTest {
    val clock = BroadcastFrameClock()
    val values = Channel<Int>(Channel.UNLIMITED)
    var count by mutableIntStateOf(0)

    val job = launch(clock) {
      moleculeFlow(mode = ContextClock, snapshotNotifier = External) {
        count
      }.collect { values.send(it) }
    }

    assertThat(values.awaitValue()).isEqualTo(0)

    count++
    runCurrent()
    clock.sendFrame(0)
    runCurrent()
    assertThat(values.tryReceive().isFailure).isTrue()

    Snapshot.sendApplyNotifications()
    runCurrent()
    clock.sendFrame(0)
    assertThat(values.awaitValue()).isEqualTo(1)

    job.cancelAndJoin()
  }

  @Test fun snapshotNotifierWhileActive() = runTest {
    val clock = BroadcastFrameClock()
    val values = Channel<Int>(Channel.UNLIMITED)
    var count by mutableIntStateOf(0)

    val job = launch(clock) {
      moleculeFlow(mode = ContextClock, snapshotNotifier = WhileActive) {
        count
      }.collect { values.send(it) }
    }

    assertThat(values.awaitValue()).isEqualTo(0)

    count++
    runCurrent()
    clock.sendFrame(0)
    assertThat(values.awaitValue()).isEqualTo(1)

    job.cancelAndJoin()
  }

  @Test fun itemsImmediate() = runTest {
    val values = Channel<Int>()

    val job = launch {
      moleculeFlow(mode = Immediate) {
        var count by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) {
          while (true) {
            delay(100)
            count++
          }
        }

        count
      }.collect { values.send(it) }
    }

    var value = values.awaitValue()
    assertThat(value).isEqualTo(0)

    advanceTimeBy(100)
    value = values.awaitValue()
    assertThat(value).isEqualTo(1)

    advanceTimeBy(100)
    value = values.awaitValue()
    assertThat(value).isEqualTo(2)

    advanceTimeBy(300)

    value = values.awaitValue()
    assertThat(value).isEqualTo(3)
    value = values.awaitValue()
    assertThat(value).isEqualTo(5)

    job.cancelAndJoin()
  }

  @Test fun errorsImmediate() = runTest {
    // Use a custom subtype to prevent coroutines from breaking referential equality.
    val runtimeException = object : RuntimeException() {}
    assertFailure {
      moleculeFlow(mode = Immediate) {
        throw runtimeException
      }.collect()
    }.isSameInstanceAs(runtimeException)
  }

  @Test fun errorDelayedImmediate() = runTest {
    val values = Channel<Int>(Channel.UNLIMITED)

    // Use a custom subtype to prevent coroutines from breaking referential equality.
    val runtimeException = object : RuntimeException() {}
    var count by mutableIntStateOf(0)
    val job = launch {
      val exception = runCatching {
        moleculeFlow(mode = Immediate) {
          if (count == 1) {
            throw runtimeException
          }
          count
        }.collect {
          values.send(it)
        }
      }.exceptionOrNull()
      assertThat(runtimeException).isSameInstanceAs(exception)
    }

    assertThat(values.awaitValue()).isEqualTo(0)

    count++
    runCurrent()
    // Verify `runRecomposeAndApplyChanges` is no longer active.
    assertThat(job.isCompleted).isTrue()
  }

  @Test fun errorInEffectImmediate() = runTest {
    val values = Channel<Int>(Channel.UNLIMITED)

    // Use a custom subtype to prevent coroutines from breaking referential equality.
    val runtimeException = object : RuntimeException() {}
    val job = launch {
      val exception = runCatching {
        moleculeFlow(mode = Immediate) {
          LaunchedEffect(Unit) {
            delay(50)
            throw runtimeException
          }
          0
        }.collect {
          values.send(it)
        }
      }.exceptionOrNull()
      assertThat(runtimeException).isSameInstanceAs(exception)
    }

    assertThat(values.awaitValue()).isEqualTo(0)

    advanceTimeBy(50)
    runCurrent()
    // Verify `runRecomposeAndApplyChanges` is no longer active.
    assertThat(job.isCompleted).isTrue()
  }

  @Test fun disposableEffectDisposesWhenScopeIsCancelledImmediate() = runTest {
    val values = Channel<Int>(Channel.UNLIMITED)

    var state: DisposableEffectState = NOT_LAUNCHED

    val job = launch {
      moleculeFlow(mode = Immediate) {
        DisposableEffect(Unit) {
          state = LAUNCHED

          onDispose {
            state = DISPOSED
          }
        }
        0
      }.collect {
        values.send(it)
      }
    }

    assertThat(values.awaitValue()).isEqualTo(0)

    job.cancelAndJoin()

    assertThat(state).isEqualTo(DISPOSED)
  }

  @Test fun snapshotNotifierExternalImmediate() = runTest {
    val values = Channel<Int>(Channel.UNLIMITED)
    var count by mutableIntStateOf(0)

    val job = launch {
      moleculeFlow(mode = Immediate, snapshotNotifier = External) {
        count
      }.collect { values.send(it) }
    }

    assertThat(values.awaitValue()).isEqualTo(0)

    count++
    runCurrent()
    assertThat(values.tryReceive().isFailure).isTrue()

    Snapshot.sendApplyNotifications()
    assertThat(values.awaitValue()).isEqualTo(1)

    job.cancelAndJoin()
  }

  private suspend fun <T> Channel<T>.awaitValue(): T = withTimeout(1000) { receive() }
}
