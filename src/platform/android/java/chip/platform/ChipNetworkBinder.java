/*
 *   Copyright (c) 2025 Project CHIP Authors
 *   All rights reserved.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *
 */
package chip.platform;

import android.net.Network;
import android.os.ParcelFileDescriptor;
import android.util.Log;

/**
 * Binds the sockets the Matter stack creates to the network the device joined at commissioning
 * time. Android app-scoped networks (WifiNetworkSpecifier) are not the system default, so a socket
 * created before the join stays unrouted unless it is explicitly bound.
 */
public final class ChipNetworkBinder {

  private static final String TAG = "ChipNetworkBinder";

  private static Network sNetwork;

  private ChipNetworkBinder() {}

  /** Called by WifiManagerImpl once the requested network is up (or null when it goes away). */
  public static void setNetwork(Network network) {
    sNetwork = network;
    if (network != null) {
      Log.d(TAG, "network available, binding Matter sockets");
      nativeOnNetworkAvailable();
    } else {
      nativeOnNetworkLost();
    }
  }

  /** Called from native for each socket the stack created (or when binding the backlog). */
  public static boolean bindSocket(int fd) {
    if (sNetwork == null) {
      return false;
    }
    ParcelFileDescriptor pfd = null;
    try {
      // fromFd() duplicates the descriptor, so binding it does not disturb the socket's owner.
      pfd = ParcelFileDescriptor.fromFd(fd);
      sNetwork.bindSocket(pfd.getFileDescriptor());
      return true;
    } catch (Exception e) {
      Log.e(TAG, "bindSocket(" + fd + ") failed", e);
      return false;
    } finally {
      if (pfd != null) {
        try {
          pfd.close();
        } catch (Exception ignored) {
          // Nothing useful to do; the duplicate is released by the close attempt above.
        }
      }
    }
  }

  private static native void nativeOnNetworkAvailable();

  private static native void nativeOnNetworkLost();
}
