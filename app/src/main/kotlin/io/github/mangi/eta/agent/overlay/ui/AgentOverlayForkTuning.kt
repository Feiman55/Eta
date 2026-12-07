package io.github.mangi.eta.agent.overlay.ui

/**
 * [Eta-Fork] Agent 浮层本地定制参数集中定义。
 *
 * 所有 fork 侧可调数值只放在本文件，AgentOverlayCapsule.kt 中仅保留对常量的引用。
 * 这样上游重构胶囊代码时，rebase 只需重新贴回一处引用，冲突面最小；
 * 若后续不再需要定制，删除本文件并还原那一处引用即可整体回退。
 */
internal object AgentOverlayForkTuning {

    /**
     * [Eta-Fork] 状态胶囊背景不透明度（0f~1f，0.3f = 不透明度 30% / 透明度 70%）。
     *
     * 收起态与展开态共用此背景层，统一取值保证视觉一致；
     * 虚拟屏帧图、微缩镜、按钮底色为独立层，不受影响。
     * 上游原值为 0.95f。
     */
    const val CAPSULE_BG_ALPHA = 0.3f

    /**
     * [Eta-Fork] 虚拟屏装裱衬底不透明度（0f~1f，0.3f = 不透明度 30% / 透明度 70%）。
     *
     * 缩起态微缩镜与展开态画布共用此衬底色（surfaceContainerHigh），统一取值保证视觉一致；
     * 帧图与按钮底色（StagePillButton）为独立层，不受影响。上游原为完全不透明（无 alpha 修饰）。
     */
    const val CANVAS_MATTE_ALPHA = 0.3f
}
