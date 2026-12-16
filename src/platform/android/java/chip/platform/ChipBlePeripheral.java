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

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;
import java.util.HashMap;
import java.util.Map;
import java.util.Locale;
import java.util.UUID;

/**
 * CHIPoBLE peripheral for the device role: advertises the Matter service so a controller can find
 * us, and serves the GATT characteristics that carry the BTP session.
 *
 * <p>The controller app only needs the central role (AndroidBleManager); this class is the missing
 * other half and is installed by apps that act as a commissionee.
 */
public class ChipBlePeripheral {

  private static final String TAG = "ChipBlePeripheral";

  private static final UUID CHIP_SERVICE_UUID =
      UUID.fromString("0000FFF6-0000-1000-8000-00805F9B34FB");
  private static final UUID CHIP_CHAR_C1 =
      UUID.fromString("18EE2EF5-263D-4559-959F-4F9C429F9D11");
  private static final UUID CHIP_CHAR_C2 =
      UUID.fromString("18EE2EF5-263D-4559-959F-4F9C429F9D12");
  private static final UUID CHIP_CHAR_C3 =
      UUID.fromString("64630238-8772-45FE-A788-D437C0E5B5B8");
  private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

  /** Default ATT MTU; the real value is reported by onMtuChanged. */
  private static final int DEFAULT_MTU = 23;

  private final Context mContext;
  private final Map<Integer, BluetoothDevice> mDevices = new HashMap<>();
  private final Map<Integer, Integer> mMtus = new HashMap<>();

  private BluetoothAdapter mAdapter;
  private BluetoothGattServer mGattServer;
  private BluetoothLeAdvertiser mAdvertiser;
  private BluetoothGattService mService;
  private int mNextConnId = 1;

  public ChipBlePeripheral(Context context) {
    mContext = context.getApplicationContext();
    restoreAdapterNameIfNeeded();
  }

  /**
   * Starts advertising the Matter service. The service data carries the onboarding discriminator
   * and vendor/product IDs, which is what a controller filters on ("MT:" payload scan).
   */
  public void startAdvertising(int discriminator, int vendorId, int productId) {
    BluetoothManager manager = (BluetoothManager) mContext.getSystemService(Context.BLUETOOTH_SERVICE);
    mAdapter = manager != null ? manager.getAdapter() : BluetoothAdapter.getDefaultAdapter();
    if (mAdapter == null || !mAdapter.isEnabled()) {
      Log.w(TAG, "Bluetooth adapter unavailable or disabled");
      return;
    }

    if (!ensureGattServer(manager)) {
      return;
    }

    if (mAdvertiser == null) {
      mAdvertiser = mAdapter.getBluetoothLeAdvertiser();
    }
    if (mAdvertiser == null) {
      Log.w(TAG, "BluetoothLeAdvertiser unavailable (adapter=" + mAdapter + ")");
      return;
    }

    // Matter spec: service data = opcode 0x00, 2-byte discriminator, 2-byte VID, 2-byte PID (LE).
    byte[] serviceData =
        new byte[] {
          0x00,
          (byte) (discriminator & 0xff),
          (byte) ((discriminator >> 8) & 0xff),
          (byte) (vendorId & 0xff),
          (byte) ((vendorId >> 8) & 0xff),
          (byte) (productId & 0xff),
          (byte) ((productId >> 8) & 0xff)
        };

    AdvertiseSettings settings =
        new AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build();
    // A human-readable name helps when scanning with generic tools. The name goes into the scan
    // response so the main packet keeps the service data; Android only advertises the adapter name,
    // so it is set for the duration of the commissioning window and restored afterwards.
    final String advertiseName = String.format(Locale.US, "MATTER-%04X", discriminator);
    if (!advertiseName.equals(mAdapter.getName()))
    {
      mSavedAdapterName = mAdapter.getName();
      if (mContext != null) {
        mContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_ORIGINAL_NAME, mSavedAdapterName)
            .apply();
      }
      if (mAdapter.setName(advertiseName))
      {
        Log.i(TAG, "adapter name set to " + advertiseName + " (was " + mSavedAdapterName + ")");
      }
      else
      {
        Log.w(TAG, "adapter setName(" + advertiseName + ") failed");
      }
    }

    AdvertiseData data =
        new AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(new ParcelUuid(CHIP_SERVICE_UUID))
            .addServiceData(new ParcelUuid(CHIP_SERVICE_UUID), serviceData)
            .build();
    AdvertiseData scanResponse = new AdvertiseData.Builder().setIncludeDeviceName(true).build();

    final StringBuilder hex = new StringBuilder();
    for (byte b : serviceData) {
      hex.append(String.format("%02x", b));
    }
    Log.i(TAG, "startAdvertising: disc=" + discriminator + " vid=" + vendorId + " pid=" + productId
            + " serviceData=" + hex + " adapterEnabled=" + mAdapter.isEnabled()
            + " multiAdvSupported=" + mAdapter.isMultipleAdvertisementSupported()
            + " leAdvertisingSupported=" + mAdapter.isLeExtendedAdvertisingSupported());

    try {
      mAdvertiser.stopAdvertising(mAdvertiseCallback);
      mAdvertiser.startAdvertising(settings, data, scanResponse, mAdvertiseCallback);
      Log.i(TAG, "startAdvertising call issued");

      // The Bluetooth stack advertises a cached local name, so a name set just before advertising
      // does not reach the air. Restart the advertiser shortly after the name change.
      if (mSavedAdapterName != null)
      {
        new Handler(Looper.getMainLooper())
            .postDelayed(
                () -> {
                  try
                  {
                    mAdvertiser.stopAdvertising(mAdvertiseCallback);
                    mAdvertiser.startAdvertising(settings, data, scanResponse, mAdvertiseCallback);
                    Log.i(TAG, "advertising restarted with local name " + mAdapter.getName());
                  }
                  catch (Exception e)
                  {
                    Log.w(TAG, "advertising restart failed", e);
                  }
                },
                1500);
      }
    } catch (Exception e) {
      Log.w(TAG, "startAdvertising threw", e);
    }
  }

  public void stopAdvertising() {
    if (mAdvertiser != null) {
      try {
        mAdvertiser.stopAdvertising(mAdvertiseCallback);
      } catch (Exception e) {
        Log.w(TAG, "stopAdvertising failed", e);
      }
    }
    if (mContext != null) {
      final SharedPreferences prefs =
          mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
      final String original = prefs.getString(PREF_ORIGINAL_NAME, null);
      if (mSavedAdapterName != null) {
        mAdapter.setName(mSavedAdapterName);
        Log.i(TAG, "adapter name restored to " + mSavedAdapterName);
        mSavedAdapterName = null;
      } else if (original != null && mAdapter.getName() != null
          && mAdapter.getName().startsWith(ADVERTISED_NAME_PREFIX)) {
        mAdapter.setName(original);
        Log.i(TAG, "adapter name restored from prefs to " + original);
      }
      prefs.edit().remove(PREF_ORIGINAL_NAME).apply();
    } else if (mSavedAdapterName != null) {
      mAdapter.setName(mSavedAdapterName);
      mSavedAdapterName = null;
    }
    Log.i(TAG, "stopAdvertising");
  }

  /** Sends a BTP packet as an indication on the characteristic CHIP picked (C2 for BTP). */
  public boolean notifyCharacteristic(int connId, byte[] svcUuid, byte[] charUuid, byte[] data) {
    BluetoothDevice device = mDevices.get(connId);
    if (device == null || mGattServer == null || mService == null) {
      Log.e(TAG, "notifyCharacteristic: no connection " + connId);
      return false;
    }
    BluetoothGattCharacteristic characteristic =
        mService.getCharacteristic(new ParcelUuid(bytesToUuid(charUuid)).getUuid());
    if (characteristic == null) {
      Log.e(TAG, "notifyCharacteristic: unknown characteristic");
      return false;
    }
    try {
      // The value-carrying overload is API 33+; setValue() + the boolean overload works on every
      // supported API level and is what the platform layer targets.
      characteristic.setValue(data);
      return mGattServer.notifyCharacteristicChanged(device, characteristic, true);
    } catch (Exception e) {
      Log.e(TAG, "notifyCharacteristic failed", e);
      return false;
    }
  }

  public int getMtu(int connId) {
    Integer mtu = mMtus.get(connId);
    return mtu != null ? mtu : DEFAULT_MTU;
  }

  public boolean closeConnection(int connId) {
    BluetoothDevice device = mDevices.remove(connId);
    mMtus.remove(connId);
    if (device == null || mGattServer == null) {
      return false;
    }
    try {
      mGattServer.cancelConnection(device);
      return true;
    } catch (Exception e) {
      Log.e(TAG, "cancelConnection failed", e);
      return false;
    }
  }

  private boolean ensureGattServer(BluetoothManager manager) {
    if (mGattServer != null) {
      return true;
    }
    if (manager == null) {
      Log.e(TAG, "BluetoothManager unavailable");
      return false;
    }

    mService = new BluetoothGattService(CHIP_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);

    // BTP: the controller writes on C1 and subscribes to indications on C2; C3 is an extra
    // writable characteristic kept for controllers that use it for standalone acks.
    BluetoothGattCharacteristic c1 =
        new BluetoothGattCharacteristic(
            CHIP_CHAR_C1,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE);
    BluetoothGattCharacteristic c2 =
        new BluetoothGattCharacteristic(
            CHIP_CHAR_C2,
            BluetoothGattCharacteristic.PROPERTY_INDICATE,
            BluetoothGattCharacteristic.PERMISSION_READ);
    BluetoothGattDescriptor cccd =
        new BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE);
    c2.addDescriptor(cccd);
    BluetoothGattCharacteristic c3 =
        new BluetoothGattCharacteristic(
            CHIP_CHAR_C3,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE);

    mService.addCharacteristic(c1);
    mService.addCharacteristic(c2);
    mService.addCharacteristic(c3);
    BluetoothGattService service = mService;

    try {
      mGattServer = manager.openGattServer(mContext, mGattServerCallback);
      if (mGattServer == null) {
        Log.e(TAG, "openGattServer returned null");
        return false;
      }
      return mGattServer.addService(service);
    } catch (Exception e) {
      Log.e(TAG, "GATT server setup failed", e);
      mGattServer = null;
      return false;
    }
  }

  private static final String PREFS_NAME = "chip_ble_peripheral_prefs";
  private static final String PREF_ORIGINAL_NAME = "original_adapter_name";
  private static final String ADVERTISED_NAME_PREFIX = "MATTER-";

  private String mSavedAdapterName;

  /**
   * Restores the adapter name left over by a previous run. The name is only reverted when
   * advertising stops, so a killed process would otherwise keep advertising the MATTER-xxx name.
   */
  private void restoreAdapterNameIfNeeded() {
    if (mContext == null || mAdapter == null) {
      return;
    }
    final String current = mAdapter.getName();
    if (current == null || !current.startsWith(ADVERTISED_NAME_PREFIX)) {
      return;
    }
    final SharedPreferences prefs = mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    final String original = prefs.getString(PREF_ORIGINAL_NAME, null);
    if (original != null && !original.equals(current)) {
      mAdapter.setName(original);
      Log.i(TAG, "restored stale adapter name: " + current + " -> " + original);
    }
    prefs.edit().remove(PREF_ORIGINAL_NAME).apply();
  }

  private final AdvertiseCallback mAdvertiseCallback =
      new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settings) {
          Log.i(TAG, "advertising started (mode=" + settings.getMode() + " txPower="
                  + settings.getTxPowerLevel() + " timeout=" + settings.getTimeout() + ")");
        }

        @Override
        public void onStartFailure(int errorCode) {
          String reason;
          switch (errorCode) {
            case AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE:
              reason = "DATA_TOO_LARGE";
              break;
            case AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS:
              reason = "TOO_MANY_ADVERTISERS";
              break;
            case AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED:
              reason = "ALREADY_STARTED";
              break;
            case AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR:
              reason = "INTERNAL_ERROR";
              break;
            case AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED:
              reason = "FEATURE_UNSUPPORTED";
              break;
            default:
              reason = "UNKNOWN";
              break;
          }
          Log.w(TAG, "advertising failed: " + reason + " (" + errorCode + ")");
        }
      };

  private final BluetoothGattServerCallback mGattServerCallback =
      new BluetoothGattServerCallback() {
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
          if (newState == BluetoothGatt.STATE_CONNECTED) {
            final int connId = mNextConnId++;
            mDevices.put(connId, device);
            mMtus.put(connId, DEFAULT_MTU);
            Log.i(TAG, "peripheral connected connId=" + connId + " device=" + device.getAddress());
            nativeOnConnected(connId, DEFAULT_MTU);
          } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
            for (Map.Entry<Integer, BluetoothDevice> entry : mDevices.entrySet()) {
              if (device.equals(entry.getValue())) {
                final int connId = entry.getKey();
                mDevices.remove(connId);
                mMtus.remove(connId);
                Log.d(TAG, "peripheral disconnected connId=" + connId);
                nativeOnDisconnected(connId);
                break;
              }
            }
          }
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int mtu) {
          for (Map.Entry<Integer, BluetoothDevice> entry : mDevices.entrySet()) {
            if (device.equals(entry.getValue())) {
              mMtus.put(entry.getKey(), mtu);
              Log.d(TAG, "MTU changed to " + mtu + " for connId=" + entry.getKey());
              break;
            }
          }
        }

        @Override
        public void onCharacteristicWriteRequest(
            BluetoothDevice device,
            int requestId,
            BluetoothGattCharacteristic characteristic,
            boolean preparedWrite,
            boolean responseNeeded,
            int offset,
            byte[] value) {
          Integer connId = connIdFor(device);
          if (connId == null) {
            if (responseNeeded) {
              mGattServer.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null);
            }
            return;
          }
          if (responseNeeded) {
            mGattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value);
          }
          Log.i(TAG, "write on " + characteristic.getUuid() + " len=" + (value == null ? 0 : value.length));
          if (value != null && value.length > 0) {
            byte[] data = value;
            if (offset > 0) {
              // Long writes are not used by BTP, but keep the data well defined.
              data = new byte[offset + value.length];
              System.arraycopy(value, 0, data, offset, value.length);
            }
            nativeOnWrite(
                connId,
                uuidBytes(characteristic.getService().getUuid()),
                uuidBytes(characteristic.getUuid()),
                data);
          }
        }

        @Override
        public void onDescriptorWriteRequest(
            BluetoothDevice device,
            int requestId,
            BluetoothGattDescriptor descriptor,
            boolean preparedWrite,
            boolean responseNeeded,
            int offset,
            byte[] value) {
          if (responseNeeded) {
            mGattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value);
          }
          Integer connId = connIdFor(device);
          if (connId == null || value == null || value.length == 0) {
            return;
          }
          boolean enabled =
              (value[0] & BluetoothGattDescriptor.ENABLE_INDICATION_VALUE[0]) != 0
                  || (value[0] & BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE[0]) != 0;
          Log.i(TAG, "descriptor write on " + descriptor.getCharacteristic().getUuid() + " enabled=" + enabled);
          nativeOnSubscribe(
              connId,
              enabled,
              uuidBytes(descriptor.getCharacteristic().getService().getUuid()),
              uuidBytes(descriptor.getCharacteristic().getUuid()));
        }

        @Override
        public void onNotificationSent(BluetoothDevice device, int status) {
          Integer connId = connIdFor(device);
          if (connId != null && status == BluetoothGatt.GATT_SUCCESS) {
            nativeOnIndicationSent(connId);
          }
        }
      };

  private Integer connIdFor(BluetoothDevice device) {
    for (Map.Entry<Integer, BluetoothDevice> entry : mDevices.entrySet()) {
      if (device.equals(entry.getValue())) {
        return entry.getKey();
      }
    }
    return null;
  }

  private static UUID bytesToUuid(byte[] raw) {
    long msb = 0;
    long lsb = 0;
    for (int i = 0; i < 8; i++) {
      msb = (msb << 8) | (raw[i] & 0xff);
    }
    for (int i = 8; i < 16; i++) {
      lsb = (lsb << 8) | (raw[i] & 0xff);
    }
    return new UUID(msb, lsb);
    }

  private static byte[] uuidBytes(UUID uuid) {
    byte[] out = new byte[16];
    long msb = uuid.getMostSignificantBits();
    long lsb = uuid.getLeastSignificantBits();
    for (int i = 0; i < 8; i++) {
      out[i] = (byte) ((msb >> (8 * (7 - i))) & 0xff);
      out[8 + i] = (byte) ((lsb >> (8 * (7 - i))) & 0xff);
    }
    return out;
  }

  // Callbacks into the CHIP BLE layer (implemented in AndroidChipPlatform-JNI.cpp).
  private native void nativeOnConnected(int connId, int mtu);

  private native void nativeOnDisconnected(int connId);

  private native void nativeOnWrite(int connId, byte[] svcUuid, byte[] charUuid, byte[] data);

  private native void nativeOnSubscribe(
      int connId, boolean enabled, byte[] svcUuid, byte[] charUuid);

  private native void nativeOnIndicationSent(int connId);
}
