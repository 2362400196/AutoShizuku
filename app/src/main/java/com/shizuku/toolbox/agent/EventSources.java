package com.shizuku.toolbox.agent;

import com.shizuku.toolbox.service.UiTreeService;

/**
 * 按 displayId 选择事件等待源（APERT Runtime P1）：
 * - displayId <= 0（主屏）：无障碍事件源（UiTreeService.eventSource，版本=STATE_EPOCH）；
 * - displayId > 0（虚拟屏）：独立的 VirtualDisplayEventSource（帧到达/生命周期），
 *   绝不混用主屏的 stateEpoch。
 */
public final class EventSources {

    private EventSources() {
    }

    public static EventWaiter.EventSource forDisplay(int displayId) {
        if (displayId > 0) {
            return VirtualDisplayEventSource.forDisplay(displayId);
        }
        return UiTreeService.eventSource();
    }
}
