package com.cs.simlab.biz.journey;

import java.util.Map;

/**
 * 输液过程进度回调：运行器在阶段推进、产生告警/环节事件时回调，由外层（web 层）落留痕库。
 *
 * <p>目的：在途状态（入座/皮试/输注中/待换水/待拔针/待缴费）不靠内存扛着，
 * 每推进一步就把当前环节、下一步待办和工作快照写库，进程重启后能对上一次跑到哪。
 */
public interface InfusionProgressSink {

    /**
     * @param stage      当前环节
     * @param nextAction 下一步待办（待换水/待巡视/待拔针/待缴费…），可空
     * @param data       当前工作快照（患者、座位、单号、药品、余量等）
     * @param step       刚发生的环节/告警事件，没有则为空
     */
    void onProgress(String stage, String nextAction, Map<String, Object> data, InfusionRunner.Step step);
}
