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

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Build;
import android.util.Log;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Joins a Wi-Fi network on behalf of the native NetworkCommissioning WiFi driver. The native side
 * hands this object over via AndroidChipPlatform.nativeSetWifiManager() and calls connect() from
 * the driver's ConnectNetwork(). The result is reported back through the native method
 * onConnectResult(int, String).
 */
public class WifiManagerImpl {

  private static final String TAG = "WifiManagerImpl";

  // Must match NetworkCommissioningStatusEnum in the Matter spec.
  private static final int STATUS_SUCCESS = 0;
  private static final int STATUS_NETWORK_NOT_FOUND = 5;
  private static final int STATUS_OTHER_CONNECTION_FAILURE = 9;

  private static final long CONNECT_POLL_INTERVAL_MS = 500;
  private static final long CONNECT_TIMEOUT_MS = 20000;

  private final Context mContext;
  private final WifiManager mWifiManager;
  private final ConnectivityManager mConnectivityManager;
  private ConnectivityManager.NetworkCallback mNetworkCallback;
  private WifiManager.MulticastLock mMulticastLock;
  private Network mBoundNetwork;
  // The suggestion added by the last connect() call, kept so disconnect() can remove it.
  private WifiNetworkSuggestion mActiveSuggestion;

  public WifiManagerImpl(Context context) {
    mContext = context;
    mWifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
    mConnectivityManager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
  }

  /**
   * Holds a multicast lock for the lifetime of the app.
   *
   * <p>Matter devices answer mDNS queries and send announcements, which needs multicast reception.
   * The framework's mdns daemon only takes a lock while an {@code NsdManager} client is active, and
   * that registration is refreshed/dropped around network changes, so a device can end up with no
   * lock and silently miss every multicast packet on builds that gate reception on it. Take our own
   * lock so discovery keeps working.
   */
  public void acquireMulticastLock() {
    if (mMulticastLock != null && mMulticastLock.isHeld()) {
      return;
    }
    if (mWifiManager == null) {
      Log.e(TAG, "cannot acquire multicast lock: no WifiManager");
      return;
    }
    mMulticastLock = mWifiManager.createMulticastLock("chipDeviceMulticastLock");
    mMulticastLock.setReferenceCounted(false);
    try {
      mMulticastLock.acquire();
      Log.d(TAG, "multicast lock acquired");
    } catch (Exception e) {
      Log.e(TAG, "multicast lock acquire failed", e);
    }
  }

  public void releaseMulticastLock() {
    if (mMulticastLock != null && mMulticastLock.isHeld()) {
      mMulticastLock.release();
      mMulticastLock = null;
      Log.d(TAG, "multicast lock released");
    }
  }

  /**
   * Connects to the given WPA2/WPA3 network. Returns immediately; the outcome is delivered
   * asynchronously through onConnectResult().
   */
  public void connect(String ssid, byte[] credentials) {
    try {
      connectInternal(ssid, credentials);
    } catch (Throwable t) {
      Log.w(TAG, "connect() threw", t);
      onConnectResult(STATUS_OTHER_CONNECTION_FAILURE, "connect threw: " + t);
    }
  }

  private void connectInternal(String ssid, byte[] credentials) {
    Log.i(TAG, "connect(): ssid=[" + ssid + "]");

    if (mWifiManager == null) {
      onConnectResult(STATUS_OTHER_CONNECTION_FAILURE, "Wi-Fi services unavailable");
      return;
    }
    if (Build.VERSION.SDK_INT < 29) {
      onConnectResult(STATUS_OTHER_CONNECTION_FAILURE, "WifiNetworkSuggestion requires API 29");
      return;
    }

    if (!mWifiManager.isWifiEnabled()) {
      // Works on older platform versions; Android 10+ may ignore it for privacy reasons, in which
      // case the suggestion below still applies as soon as Wi-Fi is enabled.
      try {
        mWifiManager.setWifiEnabled(true);
      } catch (Exception e) {
        Log.w(TAG, "setWifiEnabled failed", e);
      }
    }

    disconnect();

    final WifiNetworkSuggestion suggestion =
        new WifiNetworkSuggestion.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(new String(credentials, StandardCharsets.UTF_8))
            .build();
    if (!addSuggestion(suggestion)) {
      final WifiNetworkSuggestion saeSuggestion =
          new WifiNetworkSuggestion.Builder()
              .setSsid(ssid)
              .setWpa3Passphrase(new String(credentials, StandardCharsets.UTF_8))
              .build();
      if (!addSuggestion(saeSuggestion)) {
        onConnectResult(STATUS_OTHER_CONNECTION_FAILURE, "addNetworkSuggestions failed");
        return;
      }
      mActiveSuggestion = saeSuggestion;
    } else {
      mActiveSuggestion = suggestion;
    }

    // A suggestion only takes effect when the device is not attached to a preferred network, so
    // poll for the join instead of assuming it happened.
    final String targetSsid = ssid;
    final long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
    new Thread(
            () -> {
              while (System.currentTimeMillis() < deadline) {
                try {
                  Thread.sleep(500);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  onConnectResult(STATUS_OTHER_CONNECTION_FAILURE, "connect poll interrupted");
                  return;
                }
                final String currentSsid = getCurrentSsid();
                if (System.currentTimeMillis() % 4000 < 600) {
                  Log.i(TAG, "poll: current=[" + currentSsid + "] target=[" + targetSsid + "]");
                }
                if (targetSsid.equals(currentSsid)) {
                  Log.i(TAG, "connected to " + targetSsid);
                  onConnectResult(STATUS_SUCCESS, null);
                  return;
                }
              }
              Log.w(TAG, "timeout waiting for SSID [" + targetSsid + "]");
              onConnectResult(STATUS_NETWORK_NOT_FOUND, "timeout joining " + targetSsid);
            },
            "WifiConnectPoller")
        .start();
  }

  /** Removes the suggestion added by the last successful connect(). */
  public void disconnect() {
    Log.d(TAG, "disconnect()");
    if (mNetworkCallback != null && mConnectivityManager != null) {
      try {
        mConnectivityManager.unregisterNetworkCallback(mNetworkCallback);
      } catch (Exception e) {
        Log.e(TAG, "unregisterNetworkCallback failed", e);
      }
      mNetworkCallback = null;
    }
    if (mBoundNetwork != null && mConnectivityManager != null) {
      mConnectivityManager.bindProcessToNetwork(null);
      mBoundNetwork = null;
    }
    if (mActiveSuggestion == null || Build.VERSION.SDK_INT < 29) {
      return;
    }
    List<WifiNetworkSuggestion> suggestions = new ArrayList<>();
    suggestions.add(mActiveSuggestion);
    try {
      // Android keeps connections to removed suggestions until the network is lost,
      // so this only stops future auto-joins.
      mWifiManager.removeNetworkSuggestions(suggestions);
    } catch (Exception e) {
      Log.e(TAG, "removeNetworkSuggestions failed", e);
    }
    mActiveSuggestion = null;
  }

  /** Returns the current SSID without the surrounding quotes, or null. */
  public String getCurrentSsid() {
    if (mWifiManager == null) {
      return null;
    }
    WifiInfo info = mWifiManager.getConnectionInfo();
    if (info == null) {
      return null;
    }
    String ssid = info.getSSID();
    if (ssid == null || ssid.isEmpty() || "<unknown ssid>".equals(ssid)) {
      return null;
    }
    if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
      ssid = ssid.substring(1, ssid.length() - 1);
    }
    return ssid;
  }

  public boolean isConnected() {
    if (mWifiManager == null) {
      return false;
    }
    WifiInfo info = mWifiManager.getConnectionInfo();
    return info != null && info.getNetworkId() != -1;
  }

  private boolean addSuggestion(WifiNetworkSuggestion suggestion) {
    List<WifiNetworkSuggestion> suggestions = new ArrayList<>();
    suggestions.add(suggestion);
    try {
      int result = mWifiManager.addNetworkSuggestions(suggestions);
      Log.d(TAG, "addNetworkSuggestions result=" + result);
      return result == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS;
    } catch (Exception e) {
      // Some OEM builds throw SecurityException even with the permissions declared.
      Log.e(TAG, "addNetworkSuggestions threw", e);
      return false;
    }
  }

  /** Called from native to deliver the connect outcome; implemented in C++ JNI. */
  private native void onConnectResult(int status, String debugText);
}
