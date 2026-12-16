/*
 *
 *    Copyright (c) 2023 Project CHIP Authors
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

#include "AppImpl.h"
#include "DeviceApp-JNI.h"

#include <DeviceInfoProviderImpl.h>
#include <app/clusters/network-commissioning/network-commissioning.h>
#include <app/server/Server.h>
#include <platform/android/NetworkCommissioningDriver.h>
#include <lib/core/CHIPCore.h>
#include <lib/core/DataModelTypes.h>
#include <platform/CHIPDeviceLayer.h>

using namespace chip;
using namespace chip::DeviceLayer;

void DeviceEventCallback(const ChipDeviceEvent * event, intptr_t arg)
{
    ChipLogProgress(DeviceLayer, "DeviceEventCallback : %d", event->Type);

    switch (event->Type)
    {
    case DeviceEventType::kWiFiConnectivityChange:
        ChipLogProgress(DeviceLayer, "kWiFiConnectivityChange");
        break;
    case DeviceEventType::kInternetConnectivityChange:
        ChipLogProgress(DeviceLayer, "InternetConnectivityChange");
        break;
    case DeviceEventType::kServiceConnectivityChange:
        ChipLogProgress(DeviceLayer, "ServiceConnectivityChange");
        break;
    case DeviceEventType::kServiceProvisioningChange:
        ChipLogProgress(DeviceLayer, "ServiceProvisioningChange");
        break;
    case DeviceEventType::kCHIPoBLEConnectionEstablished:
        ChipLogProgress(DeviceLayer, "CHIPoBLE connection established");
        break;
    case DeviceEventType::kCHIPoBLEConnectionClosed:
        ChipLogProgress(DeviceLayer, "CHIPoBLE disconnected");
        break;
    case DeviceEventType::kCHIPoBLEAdvertisingChange:
        ChipLogProgress(DeviceLayer, "CHIPoBLEAdvertisingChange");
        break;
    case DeviceEventType::kInterfaceIpAddressChanged:
        ChipLogProgress(DeviceLayer, "InterfaceIpAddressChanged");
        break;
    case DeviceEventType::kCommissioningComplete:
        ChipLogProgress(DeviceLayer, "Commissioning complete");
        break;
    case DeviceEventType::kOperationalNetworkEnabled:
        ChipLogProgress(DeviceLayer, "OperationalNetworkEnabled");
        break;
    case DeviceEventType::kDnssdInitialized:
        ChipLogProgress(DeviceLayer, "DnssdPlatformInitialized");
        break;
    }

    DeviceAppJNIMgr().PostEvent(event->Type);
}

static int kFabricRemoved = 0x9FFF; // out of public event range (0x8000)

class FabricDelegate : public FabricTable::Delegate
{
    void OnFabricRemoved(const FabricTable & fabricTable, FabricIndex fabricIndex) override
    {
        ChipLogProgress(DeviceLayer, "OnFabricRemoved():FabricCount[%d],FabricIndex[%d]", fabricTable.FabricCount(), fabricIndex);
        if (fabricTable.FabricCount() == 0)
        {
            DeviceAppJNIMgr().PostEvent(kFabricRemoved);
        }
    }
};

static FabricDelegate gFabricDelegate;

// The code-driven LocalizationConfiguration / TimeFormatLocalization clusters
// call GetDeviceInfoProvider() during init and abort when none is set.
static DeviceLayer::DeviceInfoProviderImpl gDeviceInfoProvider;

// The device app acts as a Wi-Fi commissionee: the phone controller hands us SSID and
// credentials, and this driver makes Android join that network.
static chip::app::Clusters::NetworkCommissioning::Instance gWiFiNetworkCommissioning(
    chip::kRootEndpointId, &chip::DeviceLayer::NetworkCommissioning::AndroidWiFiDriver::GetInstance());

namespace {
bool gNetworkCommissioningRegistered = false;
} // namespace

CHIP_ERROR PostServerInit()
{
    // Each "Start" in the app restarts the Matter service, which runs this again in the same
    // process. The data model registry outlives Server::Shutdown(), so re-registering must first
    // drop the previous registration instead of failing (a failure here used to abort the app).
    if (gNetworkCommissioningRegistered)
    {
        gWiFiNetworkCommissioning.Shutdown();
        gNetworkCommissioningRegistered = false;
    }

    // Registered once the server's data-model registry exists; the Wi-Fi feature bit of the
    // cluster is derived from the driver pointer we pass in.
    CHIP_ERROR err = gWiFiNetworkCommissioning.Init();
    if (err != CHIP_NO_ERROR)
    {
        ChipLogError(DeviceLayer, "NetworkCommissioning init failed: %" CHIP_ERROR_FORMAT, err.Format());
        return err;
    }
    gNetworkCommissioningRegistered = true;

    // Keep the operational record announced: some APs (phone hotspots in particular) do not
    // forward multicast queries between clients, so controllers rely on our announcements.
    chip::DeviceLayer::NetworkCommissioning::AndroidWiFiDriver::RefreshDnsSdAnnouncements();
    return CHIP_NO_ERROR;
}

void PreServerShutdown()
{
    if (gNetworkCommissioningRegistered)
    {
        gWiFiNetworkCommissioning.Shutdown();
        gNetworkCommissioningRegistered = false;
    }
}

CHIP_ERROR PreServerInit()
{
    /**
     * Apply any user-defined configurations prior to initializing Server.
     *
     * Ex.
     *   DnssdServer::Instance().SetExtendedDiscoveryTimeoutSecs(userTimeoutSecs);
     *
     */

    chip::DeviceLayer::SetDeviceInfoProvider(&gDeviceInfoProvider);

    (void) chip::DeviceLayer::PlatformMgr().AddEventHandler(DeviceEventCallback, reinterpret_cast<intptr_t>(nullptr));
    (void) Server::GetInstance().GetFabricTable().AddFabricDelegate(&gFabricDelegate);

    return CHIP_NO_ERROR;
}
