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

#pragma once

namespace chip {
namespace Inet {

/// Called once per UDP socket the Matter stack creates, so a platform can bind that socket to the
/// network it wants Matter traffic to use. Android needs this: a device app that joins a Wi-Fi
/// network at commissioning time gets an app-scoped network, and sockets created before the join
/// are not routed to it by the system.
using UdpSocketCreatedHook = void (*)(int fd);

void SetUdpSocketCreatedHook(UdpSocketCreatedHook hook);
void NotifyUdpSocketCreated(int fd);

} // namespace Inet
} // namespace chip
