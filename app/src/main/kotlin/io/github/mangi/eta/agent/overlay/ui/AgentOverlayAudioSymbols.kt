package io.github.mangi.eta.agent.overlay.ui

import top.yukonga.miuix.kmp.symbol.SymbolCategory
import top.yukonga.miuix.kmp.symbol.VariableSymbol

/**
 * [Eta-Fork] 手动虚拟屏静音态图标。
 * 直接复用 MiuixIcons.Symbol.Notifications 的铃铛轮廓（外框、内挖空与铃舌），
 * 叠加同向 45° 斜杠；与有声态共用同一 VariableSymbol 渲染与缩放管线，
 * 因此铃铛形状、尺寸、字重和着色完全一致。
 */
internal val ManualVirtualDisplayMutedSymbol: VariableSymbol = VariableSymbol(
    name = "ManualVirtualDisplayMuted",
    category = SymbolCategory.Core,
    encodedData = "[Glj5,Y9~+~XgV^Xe4hRj.RRK#l6t!t&a#?/K+;sbT06BVj^u+B[}Hk9pgO2Jx<!F#8.AjT@)!6k!!+11jlK@.e~X@oD+e,1&B/N2?9^=w?tC/E&Di33txvS6?+hS%L&-v%!.ALHA)M~jQ{k00C~Hxp[`~Vn8u?~5#Q^+~=!l't+{BT9M5!Z3~<8:L+PgH}R?hH0FJb#oR#sY#I'++E[N.C&b@;[D#LXQ9]4q(HWz9@.)BXu[~k'FFx/C<T9>Pb4RV#!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!",
)
