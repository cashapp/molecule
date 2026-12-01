/*
 * Copyright (C) 2023 Square, Inc.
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

import androidx.compose.runtime.MonotonicFrameClock

/**
 * A [MonotonicFrameClock] which produces frames synchronized with the refresh rate of the
 * device's display using the platform's display link: `CVDisplayLink` on macOS and
 * `CADisplayLink` on iOS and tvOS.
 *
 * The display link only runs while someone is awaiting a frame, so no work is done while idle.
 */
public expect object DisplayLinkClock : MonotonicFrameClock {
  override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R
}
