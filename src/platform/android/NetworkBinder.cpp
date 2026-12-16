/*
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

#include <inet/PlatformNetworkBinding.h>
#include <jni.h>
#include <lib/support/JniReferences.h>
#include <lib/support/logging/CHIPLogging.h>

namespace chip {
namespace DeviceLayer {
namespace Android {

// Sockets the Matter stack created. They are recorded so that sockets opened before the device
// joined a Wi-Fi network can be bound once the network shows up.
static constexpr int kMaxTrackedSockets = 32;

static jclass sBinderClass         = nullptr;
static jmethodID sBindSocketMethod = nullptr;
static bool sHasNetwork            = false;
static int sTrackedFds[kMaxTrackedSockets] = {};

static void BindOne(JNIEnv * env, int fd)
{
    if (env == nullptr || sBinderClass == nullptr || sBindSocketMethod == nullptr)
    {
        return;
    }
    env->CallStaticBooleanMethod(sBinderClass, sBindSocketMethod, static_cast<jint>(fd));
    if (env->ExceptionCheck())
    {
        env->ExceptionClear();
    }
}

static void OnUdpSocketCreated(int fd)
{
    for (int & tracked : sTrackedFds)
    {
        if (tracked == 0)
        {
            tracked = fd;
            break;
        }
    }

    if (!sHasNetwork)
    {
        return;
    }

    BindOne(JniReferences::GetInstance().GetEnvForCurrentThread(), fd);
}

void InitNetworkBinder()
{
    Inet::SetUdpSocketCreatedHook(&OnUdpSocketCreated);
    ChipLogProgress(DeviceLayer, "Android socket-to-network binder installed");
}

void OnNetworkAvailable(JNIEnv * env, jclass clazz)
{
    if (env == nullptr)
    {
        return;
    }

    if (sBinderClass == nullptr)
    {
        sBinderClass      = static_cast<jclass>(env->NewGlobalRef(clazz));
        sBindSocketMethod = env->GetStaticMethodID(clazz, "bindSocket", "(I)Z");
        env->ExceptionClear();
    }

    sHasNetwork = true;
    for (int fd : sTrackedFds)
    {
        if (fd > 0)
        {
            BindOne(env, fd);
        }
    }
}

void OnNetworkLost()
{
    sHasNetwork = false;
}

} // namespace Android
} // namespace DeviceLayer
} // namespace chip

// Called from ChipNetworkBinder.java once the app-scoped Wi-Fi network is available (or gone).
extern "C" JNIEXPORT void JNICALL Java_chip_platform_ChipNetworkBinder_nativeOnNetworkAvailable(JNIEnv * env, jclass clazz)
{
    chip::DeviceLayer::Android::OnNetworkAvailable(env, clazz);
}

extern "C" JNIEXPORT void JNICALL Java_chip_platform_ChipNetworkBinder_nativeOnNetworkLost(JNIEnv *, jclass)
{
    chip::DeviceLayer::Android::OnNetworkLost();
}
