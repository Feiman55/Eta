package io.github.mangi.eta.agent.overlay

/**
 * [Eta-Fork] Agent 浮层 / 系统流体云协同的本地定制开关集中定义。
 *
 * 所有 fork 侧新增开关与运行时标志只放在本文件，业务代码中仅保留对这里常量/标志的引用。
 * 这样上游 rebase 时冲突集中、抛弃时只需把总开关置 false 或删除本文件并还原引用即可整体回退。
 */
internal object AgentOverlayForkTuning {

    /**
     * [Eta-Fork] 总开关：GUI / 虚拟屏期间由系统流体云接管状态显示，隐藏自绘收起态胶囊；
     * 流体云的“查看”改为展开虚拟屏画布，画布点上方收回后移除浮层、只剩流体云。
     *
     * 置 false 即完全回到上游现状：流体云被 GUI 压掉、自绘胶囊照常显示。
     */
    const val FLUID_CLOUD_DRIVES_GUI = true

    /**
     * [Eta-Fork] 运行时标志：当前是否处于“流体云驱动 GUI”状态。
     * 由 AgentRuntimeService 在发布执行状态时更新，浮层据此决定是否显示收起态胶囊、收起终点如何走。
     * 仅进程内有效，不持久化。
     */
    @Volatile
    var fluidCloudCurrentlyActive: Boolean = false
}
