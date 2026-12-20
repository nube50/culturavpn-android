package io.nekohasekai.sagernet.aidl;

import io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback;

interface ISagerNetService {
  int getState();
  String getProfileName();

  void registerCallback(in ISagerNetServiceCallback cb, int id);
  oneway void unregisterCallback(in ISagerNetServiceCallback cb);

  int urlTest();

  String getYggdrasilPeers();
  String getYggdrasilRouting();
  String resolveHost(String host);
  int getYggSocksPort();

  /**
   * Forward a TCP port from the device's Yggdrasil address to 127.0.0.1:<port>
   * for as long as the VPN service stays up. Returns "ok" on success or
   * "ERROR:<reason>" on failure (no Ygg instance, busy port, etc).
   */
  String forwardYggPort(int port);

  /** Active Yggdrasil overlay address as a bare IPv6, or empty if none. */
  String getYggSelfAddress();
}
