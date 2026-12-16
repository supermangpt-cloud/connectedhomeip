/*
 *
 *    Copyright (c) 2025 Project CHIP Authors
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

#pragma once

#include <jni.h>
#include <lib/core/CHIPCore.h>
#include <lib/support/JniReferences.h>
#include <lib/support/Span.h>
#include <platform/NetworkCommissioning.h>
#include <platform/internal/DeviceNetworkInfo.h>

namespace chip {
namespace DeviceLayer {
namespace NetworkCommissioning {

constexpr uint8_t kMaxWiFiNetworks        = 1;
constexpr uint8_t kScanNetworkTimeoutSec  = 10;
constexpr uint8_t kConnectNetworkTimeoutSec = 30;

class AndroidWiFiDriver final : public WiFiDriver
{
public:
    void InitializeWithObject(jobject managerObject);

    // Called from WifiManagerImpl.onConnectResult() on the Java callback thread.
    void OnConnectResult(int status);

    static AndroidWiFiDriver & GetInstance();

    /// Re-announces the operational DNS-SD record for a while. Android hotspots do not always
    /// deliver multicast queries between clients, so unsolicited announcements are what makes the
    /// device discoverable after it joins.
    static void RefreshDnsSdAnnouncements();

    // BaseDriver
    NetworkIterator * GetNetworks() override;
    CHIP_ERROR Init(BaseDriver::NetworkStatusChangeCallback * networkStatusChangeCallback) override;
    void Shutdown() override;

    // WirelessDriver
    uint8_t GetMaxNetworks() override { return kMaxWiFiNetworks; }
    uint8_t GetScanNetworkTimeoutSeconds() override { return kScanNetworkTimeoutSec; }
    uint8_t GetConnectNetworkTimeoutSeconds() override { return kConnectNetworkTimeoutSec; }

    CHIP_ERROR CommitConfiguration() override;
    CHIP_ERROR RevertConfiguration() override;

    Status RemoveNetwork(ByteSpan networkId, MutableCharSpan & outDebugText, uint8_t & outNetworkIndex) override;
    Status ReorderNetwork(ByteSpan networkId, uint8_t index, MutableCharSpan & outDebugText) override;
    void ConnectNetwork(ByteSpan networkId, ConnectCallback * callback) override;

    // WiFiDriver
    Status AddOrUpdateNetwork(ByteSpan ssid, ByteSpan credentials, MutableCharSpan & outDebugText,
                              uint8_t & outNetworkIndex) override;
    void ScanNetworks(ByteSpan ssid, ScanCallback * callback) override;
    uint32_t GetSupportedWiFiBandsMask() const override
    {
        // 2.4 GHz and 5 GHz; matches what Android WifiManager generally supports on phones.
        return static_cast<uint32_t>((1UL << chip::to_underlying(WiFiBandEnum::k2g4)) |
                                     (1UL << chip::to_underlying(WiFiBandEnum::k5g)));
    }

private:
    AndroidWiFiDriver() = default;

    void CallJavaConnect(const char * ssid, size_t ssidLen, const uint8_t * credentials, size_t credentialsLen);

    class WiFiNetworkIterator final : public NetworkIterator
    {
    public:
        WiFiNetworkIterator(AndroidWiFiDriver * aDriver) : mDriver(aDriver) {}
        size_t Count() override;
        bool Next(Network & item) override;
        void Release() override { delete this; }

    private:
        AndroidWiFiDriver * mDriver;
        bool mExhausted = false;
    };

    // SSID (≤32 bytes) and credentials (≤64 bytes) stored in flat arrays because the
    // ConnectNetwork/OnConnectResult calls happen on different threads.
    uint8_t mSsid[chip::DeviceLayer::Internal::kMaxWiFiSSIDLength]     = {};
    size_t mSsidLen                                  = 0;
    uint8_t mCredentials[chip::DeviceLayer::Internal::kMaxWiFiKeyLength] = {};
    size_t mCredentialsLen                           = 0;

    ConnectCallback * mpConnectCallback             = nullptr;
    BaseDriver::NetworkStatusChangeCallback * mpNetworkStatusChangeCallback = nullptr;

    // Java-side WifiManagerImpl reference and its methods.
    JniGlobalReference mWifiManagerObject;
    jmethodID mConnectMethod     = nullptr;
    jmethodID mDisconnectMethod  = nullptr;
    jmethodID mGetSsidMethod     = nullptr;
};

} // namespace NetworkCommissioning
} // namespace DeviceLayer
} // namespace chip
