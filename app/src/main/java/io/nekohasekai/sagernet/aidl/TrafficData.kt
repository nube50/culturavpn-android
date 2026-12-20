package io.nekohasekai.sagernet.aidl

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
data class TrafficData(
    var id: Long = 0L,
    var tx: Long = 0L,
    var rx: Long = 0L,
    var yggPeerCount: Int = -1,
    var yggProbeStatus: Int = -1, // -1=N/A, 0=none, 1=main only, 2=ru only, 3=both
    var yggAddress: String = "",
    var probeStatus: Int = -1, // -1=N/A, 0=none, 1=RUS only, 2=GLOBAL only, 3=both
    var vkturnActive: Boolean = false, // VK-TURN failback tunnel currently active
    // Unified Plan-B indicator (🅱️ + W/V letters). planBWb/planBVk carry the
    // io.nekohasekai.sagernet.planb.TunnelState ordinal of each leg
    // (0=OFF,1=BOOTSTRAPPING,2=CARRYING,3=FLAGGED,4=DOWN).
    var planBActive: Boolean = false,
    var planBWb: Int = 0,
    var planBVk: Int = 0,
) : Parcelable
