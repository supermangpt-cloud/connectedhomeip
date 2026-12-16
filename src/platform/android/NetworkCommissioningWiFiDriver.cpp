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

#include <lib/support/CodeUtils.h>
#include <lib/support/JniTypeWrappers.h>
#include <lib/support/SafeInt.h>
#include <app/server/Dnssd.h>
#include <platform/CHIPDeviceLayer.h>

#include "NetworkCommissioningDriver.h"

namespace chip {
namespace DeviceLayer {
namespace Android {
void InitNetworkBinder();
}
} // namespace DeviceLayer
} // namespace chip

using namespace chip;
using namespace chip::DeviceLayer::Internal;

namespace chip {
namespace DeviceLayer {
namespace NetworkCommissioning {

namespace {

// Status values from the Java side, matching NetworkCommissioningStatusEnum.
// Keep in sync with WifiManagerImpl.java.
constexpr int kJavaStatusSuccess = 0;
// Ten minutes of unsolicited announcements: long enough for a controller to (re)discover us on
// networks that drop multicast queries.
constexpr int kDnssdRefreshAttempts = 120;
constexpr System::Clock::Milliseconds32 kDnssdRefreshInterval(5000);

int sDnssdRefreshRemaining = 0;

void DnssdRefreshTimer(System::Layer * layer, void * appState)
{
    auto & dnssdServer = chip::app::DnssdServer::Instance();

    // Only re-announce: tearing the registration down (StopServer) and rebuilding it races with
    // the platform's own DNS-SD bookkeeping and can leave the node unregistered entirely.
    (void) dnssdServer.AdvertiseOperational();
    ChipLogProgress(DeviceLayer, "DNS-SD re-announce (%d left)", sDnssdRefreshRemaining);

    if (--sDnssdRefreshRemaining > 0)
    {
        (void) layer->StartTimer(kDnssdRefreshInterval, DnssdRefreshTimer, nullptr);
    }
}

} // namespace

AndroidWiFiDriver & AndroidWiFiDriver::GetInstance()
{
    static AndroidWiFiDriver sInstance;
    return sInstance;
}

void AndroidWiFiDriver::RefreshDnsSdAnnouncements()
{
    sDnssdRefreshRemaining = kDnssdRefreshAttempts;
    (void) DeviceLayer::SystemLayer().StartTimer(System::Clock::Milliseconds32(2500), DnssdRefreshTimer, nullptr);
}

void AndroidWiFiDriver::InitializeWithObject(jobject managerObject)
{
    // Install the socket-to-network hook before the server opens its UDP sockets.
    chip::DeviceLayer::Android::InitNetworkBinder();

    JNIEnv * env = JniReferences::GetInstance().GetEnvForCurrentThread();
    VerifyOrReturn(env != nullptr, ChipLogError(DeviceLayer, "Failed to GetEnvForCurrentThread for WifiManagerImpl"));

    VerifyOrReturn(mWifiManagerObject.Init(managerObject) == CHIP_NO_ERROR,
                   ChipLogError(DeviceLayer, "Failed to init mWifiManagerObject"));

    jclass managerClass = env->GetObjectClass(managerObject);
    VerifyOrReturn(managerClass != nullptr, ChipLogError(DeviceLayer, "Failed to get WifiManagerImpl Java class"));

    mConnectMethod = env->GetMethodID(managerClass, "connect", "(Ljava/lang/String;[B)V");
    VerifyOrReturn(mConnectMethod != nullptr, ChipLogError(DeviceLayer, "Failed to access WifiManagerImpl 'connect' method"));
    env->ExceptionClear();

    mDisconnectMethod = env->GetMethodID(managerClass, "disconnect", "()V");
    VerifyOrReturn(mDisconnectMethod != nullptr, ChipLogError(DeviceLayer, "Failed to access WifiManagerImpl 'disconnect' method"));
    env->ExceptionClear();

    mGetSsidMethod = env->GetMethodID(managerClass, "getCurrentSsid", "()Ljava/lang/String;");
    VerifyOrReturn(mGetSsidMethod != nullptr, ChipLogError(DeviceLayer, "Failed to access WifiManagerImpl 'getCurrentSsid' method"));
    env->ExceptionClear();

    ChipLogProgress(DeviceLayer, "AndroidWiFiDriver: Java WifiManagerImpl initialized");
}

CHIP_ERROR AndroidWiFiDriver::Init(BaseDriver::NetworkStatusChangeCallback * networkStatusChangeCallback)
{
    ChipLogProgress(DeviceLayer, "AndroidWiFiDriver::Init");
    mpNetworkStatusChangeCallback = networkStatusChangeCallback;
    return CHIP_NO_ERROR;
}

void AndroidWiFiDriver::Shutdown()
{
    mpNetworkStatusChangeCallback = nullptr;
    mpConnectCallback             = nullptr;
}

CHIP_ERROR AndroidWiFiDriver::CommitConfiguration()
{
    // The Wi-Fi suggestion is committed through Android's own suggestion store on
    // connect; nothing else to persist.
    return CHIP_NO_ERROR;
}

CHIP_ERROR AndroidWiFiDriver::RevertConfiguration()
{
    // Nothing to revert: the staging network only differs from the committed one
    // between AddOrUpdateNetwork and CommitConfiguration, and Android owns the
    // actual join state.
    return CHIP_NO_ERROR;
}

Status AndroidWiFiDriver::AddOrUpdateNetwork(ByteSpan ssid, ByteSpan credentials, MutableCharSpan & outDebugText,
                                              uint8_t & outNetworkIndex)
{
    outDebugText.reduce_size(0);
    outNetworkIndex = 0;
    VerifyOrReturnError(!ssid.empty() && ssid.size() <= sizeof(mSsid), Status::kOutOfRange);
    VerifyOrReturnError(credentials.size() <= sizeof(mCredentials), Status::kOutOfRange);

    memcpy(mSsid, ssid.data(), ssid.size());
    mSsidLen = ssid.size();
    memcpy(mCredentials, credentials.data(), credentials.size());
    mCredentialsLen = credentials.size();

    ChipLogProgress(DeviceLayer, "AndroidWiFiDriver::AddOrUpdateNetwork ssid len %u", static_cast<unsigned>(mSsidLen));
    return Status::kSuccess;
}

Status AndroidWiFiDriver::RemoveNetwork(ByteSpan networkId, MutableCharSpan & outDebugText, uint8_t & outNetworkIndex)
{
    outDebugText.reduce_size(0);
    outNetworkIndex = 0;
    VerifyOrReturnError(ByteSpan(mSsid, mSsidLen).data_equal(networkId), Status::kNetworkIDNotFound);

    if (mWifiManagerObject.HasValidObjectRef() && mDisconnectMethod != nullptr)
    {
        JNIEnv * env = JniReferences::GetInstance().GetEnvForCurrentThread();
        if (env != nullptr)
        {
            DeviceLayer::StackUnlock unlock;
            env->CallVoidMethod(mWifiManagerObject.ObjectRef(), mDisconnectMethod);
            if (env->ExceptionCheck())
            {
                ChipLogError(DeviceLayer, "Java exception in WifiManagerImpl::disconnect");
                env->ExceptionDescribe();
                env->ExceptionClear();
            }
        }
    }

    mSsidLen        = 0;
    mCredentialsLen = 0;
    return Status::kSuccess;
}

Status AndroidWiFiDriver::ReorderNetwork(ByteSpan networkId, uint8_t index, MutableCharSpan & outDebugText)
{
    outDebugText.reduce_size(0);
    VerifyOrReturnError(index == 0, Status::kOutOfRange);
    VerifyOrReturnError(ByteSpan(mSsid, mSsidLen).data_equal(networkId), Status::kNetworkIDNotFound);
    // Only one network is supported, so reorder is a no-op.
    return Status::kSuccess;
}

void AndroidWiFiDriver::CallJavaConnect(const char * ssid, size_t ssidLen, const uint8_t * credentials,
                                         size_t credentialsLen)
{
    JNIEnv * env = JniReferences::GetInstance().GetEnvForCurrentThread();
    VerifyOrReturn(env != nullptr, ChipLogError(DeviceLayer, "Failed to GetEnvForCurrentThread for connect"));
    VerifyOrReturn(mWifiManagerObject.HasValidObjectRef() && mConnectMethod != nullptr,
                   ChipLogError(DeviceLayer, "WifiManagerImpl not initialized"));

    // SSIDs are not guaranteed to be NUL-terminated, and the Java API takes a String;
    // copy into a NUL-terminated buffer on the stack (max SSID is 32 bytes).
    char ssidBuf[chip::DeviceLayer::Internal::kMaxWiFiSSIDLength + 1];
    memcpy(ssidBuf, ssid, ssidLen);
    ssidBuf[ssidLen] = '\0';

    jstring jniSsid = env->NewStringUTF(ssidBuf);
    VerifyOrReturn(jniSsid != nullptr, ChipLogError(DeviceLayer, "Failed to create SSID string"));

    jbyteArray jniCredentials = env->NewByteArray(static_cast<jsize>(credentialsLen));
    VerifyOrReturn(jniCredentials != nullptr, ChipLogError(DeviceLayer, "Failed to create credentials array"));

    env->SetByteArrayRegion(jniCredentials, 0, static_cast<jsize>(credentialsLen),
                            reinterpret_cast<const jbyte *>(credentials));

    {
        DeviceLayer::StackUnlock unlock;
        ChipLogProgress(DeviceLayer, "AndroidWiFiDriver: calling Java connect('%s')", ssidBuf);
        env->CallVoidMethod(mWifiManagerObject.ObjectRef(), mConnectMethod, jniSsid, jniCredentials);
    }

    if (env->ExceptionCheck())
    {
        ChipLogError(DeviceLayer, "Java exception in WifiManagerImpl::connect");
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
}

void AndroidWiFiDriver::ConnectNetwork(ByteSpan networkId, ConnectCallback * callback)
{
    ChipLogProgress(DeviceLayer, "AndroidWiFiDriver::ConnectNetwork");
    VerifyOrReturn(mpConnectCallback == nullptr, callback->OnResult(Status::kOtherConnectionFailure, CharSpan(), 0));
    VerifyOrReturn(ByteSpan(mSsid, mSsidLen).data_equal(networkId),
                   callback->OnResult(Status::kNetworkIDNotFound, CharSpan(), 0));

    mpConnectCallback = callback;
    CallJavaConnect(reinterpret_cast<const char *>(mSsid), mSsidLen, mCredentials, mCredentialsLen);
}

void AndroidWiFiDriver::OnConnectResult(int status)
{
    // Called on the Java WifiManagerImpl callback thread; hop onto the CHIP event
    // loop before touching the driver state below.
    int statusCopy = status;
    (void) DeviceLayer::PlatformMgr().ScheduleWork(
        [](intptr_t arg) {
            AndroidWiFiDriver & driver = GetInstance();
            Status networkingStatus    = (arg == kJavaStatusSuccess) ? Status::kSuccess : static_cast<Status>(arg);

            ChipLogProgress(DeviceLayer, "AndroidWiFiDriver::OnConnectResult status %u",
                            static_cast<unsigned>(to_underlying(networkingStatus)));

            if (driver.mpNetworkStatusChangeCallback != nullptr)
            {
                driver.mpNetworkStatusChangeCallback->OnNetworkingStatusChange(
                    networkingStatus, MakeOptional(ByteSpan(driver.mSsid, driver.mSsidLen)),
                    networkingStatus == Status::kSuccess ? NullOptional : MakeOptional(static_cast<int32_t>(0)));
            }

            if (networkingStatus == Status::kSuccess)
            {
                // The device moved to a different network: DNS-SD registrations were made on the
                // old interface. Re-register once, then re-announce a few times while the
                // controller is resolving our operational service.
                RefreshDnsSdAnnouncements();
            }

            if (driver.mpConnectCallback != nullptr)
            {
                driver.mpConnectCallback->OnResult(networkingStatus, CharSpan(), 0);
                driver.mpConnectCallback = nullptr;
            }
        },
        static_cast<intptr_t>(statusCopy));
}

size_t AndroidWiFiDriver::WiFiNetworkIterator::Count()
{
    return (mDriver != nullptr && mDriver->mSsidLen != 0) ? 1 : 0;
}

bool AndroidWiFiDriver::WiFiNetworkIterator::Next(Network & item)
{
    if (mExhausted || mDriver == nullptr || mDriver->mSsidLen == 0)
    {
        return false;
    }

    memcpy(item.networkID, mDriver->mSsid, mDriver->mSsidLen);
    item.networkIDLen = static_cast<uint8_t>(mDriver->mSsidLen);
    item.connected    = false;

    if (mDriver->mWifiManagerObject.HasValidObjectRef() && mDriver->mGetSsidMethod != nullptr)
    {
        JNIEnv * env = JniReferences::GetInstance().GetEnvForCurrentThread();
        if (env != nullptr)
        {
            DeviceLayer::StackUnlock unlock;
            jstring currentSsid = static_cast<jstring>(env->CallObjectMethod(mDriver->mWifiManagerObject.ObjectRef(),
                                                                              mDriver->mGetSsidMethod));
            if (env->ExceptionCheck())
            {
                env->ExceptionClear();
            }
            else if (currentSsid != nullptr)
            {
                JniUtfString ssidStr(env, currentSsid);
                item.connected = (ssidStr.size() == static_cast<jsize>(mDriver->mSsidLen)) &&
                    (memcmp(ssidStr.c_str(), mDriver->mSsid, mDriver->mSsidLen) == 0);
            }
        }
    }

    mExhausted = true;
    return true;
}

NetworkIterator * AndroidWiFiDriver::GetNetworks()
{
    return new WiFiNetworkIterator(this);
}

void AndroidWiFiDriver::ScanNetworks(ByteSpan ssid, ScanCallback * callback)
{
    // Scanning is not supported on this driver; report an empty successful scan.
    ChipLogProgress(DeviceLayer, "AndroidWiFiDriver::ScanNetworks (not supported, returning empty)");
    callback->OnFinished(Status::kSuccess, CharSpan(), nullptr);
}

} // namespace NetworkCommissioning
} // namespace DeviceLayer
} // namespace chip
