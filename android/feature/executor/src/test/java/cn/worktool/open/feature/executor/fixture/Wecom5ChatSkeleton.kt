/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.fixture

import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode

/**
 * 企微 5.0.13(84802) 群聊页**真实骨架**构造器（JVM 单测夹具）。
 *
 * 只读参考夹具（app 模块测试资源，已复制到本模块 `resources/wecom-5_0_13-84802/`）：
 * `group-chat-incoming-human-structure-probe.txt`（真人入向行 + 出向行 + 机器人行）、
 * `group-chat-incoming-robot-reply-sanitized.xml`（机器人入向行）。本文件把类名、资源 ID 后缀、
 * 层级与**首子节点顺序**逐项按夹具建模，文本一律合成值。
 *
 * 列表 `ListView j62` > 行 `RelativeLayout cyi` > [可选时间头 `LinearLayout izi`] + 气泡外层 `RelativeLayout ixq`：
 * - [humanRow] 真人入向：ixq > [头像 `ImageView j3b`（靠左）, 内容列 `RelativeLayout j3o` > [发送者头部
 *   `android.view.ViewGroup j77` > `TextView` 昵称, 正文 `RelativeLayout ixb` > `ixa` > `LinearLayout ibi` >
 *   `LinearLayout ica` > `FrameLayout j54` > `TextView ith`, 空尾容器…], `LinearLayout iyc`]
 * - [robotRow] 机器人入向：ixq > [发送者头部 `android.view.ViewGroup j78` > (`TextView` 昵称, 空 `TextView`),
 *   正文容器 `RelativeLayout ixa` > `LinearLayout ibi` > `RelativeLayout` > `LinearLayout itm` >
 *   `FrameLayout iti` > `TextView ith`]
 * - [outgoingRow] 出向（本机）：ixq > [内容容器 `RelativeLayout j3n` > [状态位 `RelativeLayout iup` > `TextView izm`,
 *   `LinearLayout ixa` > `LinearLayout ibi` > `FrameLayout` > `TextView ith`], 头像 `ImageView j3b`（靠右）, 空尾…]
 *   ——**没有任何发送者结构/昵称**
 *
 * 真机 ith 为 clickable=false/long-clickable=true；FakeExecutorNode 无 long-clickable 字段，
 * 执行器全流程用例需以 clickable=true 表达可长按（见 FakeExecutorNode 注释），纯定位用例可按真机置 false。
 */
object Wecom5ChatSkeleton {

    private const val PKG = "com.tencent.wework:id/"
    const val LIST_VIEW = "android.widget.ListView"
    const val RELATIVE_LAYOUT = "android.widget.RelativeLayout"
    const val LINEAR_LAYOUT = "android.widget.LinearLayout"
    const val FRAME_LAYOUT = "android.widget.FrameLayout"
    const val IMAGE_VIEW = "android.widget.ImageView"

    /** 一行的产物：行节点（挂到 ListView）+ 消息文本节点 ith（定位/长按锚）。 */
    class Row(val node: FakeExecutorNode, val textNode: FakeExecutorNode)

    private fun id(suffix: String) = PKG + suffix

    /** 时间头：`LinearLayout izi` > `RelativeLayout izk` > `RelativeLayout` > `LinearLayout` > `TextView iuc`。 */
    fun timeHeader(text: String): FakeExecutorNode = fakeNode(cls = LINEAR_LAYOUT, resId = id("izi")) {
        add(
            fakeNode(cls = RELATIVE_LAYOUT, resId = id("izk")) {
                add(
                    fakeNode(cls = RELATIVE_LAYOUT) {
                        add(fakeNode(cls = LINEAR_LAYOUT) { add(fakeNode(text = text, resId = id("iuc"), cls = TEXT_VIEW)) })
                    },
                )
            },
        )
    }

    /** 系统提示卡片行（夹具中无 id 的 RelativeLayout 行 > j75/j73 两张卡 > `TextView iuc`）。 */
    fun noticeRow(text: String): FakeExecutorNode = fakeNode(cls = RELATIVE_LAYOUT) {
        add(
            fakeNode(cls = RELATIVE_LAYOUT, resId = id("j75")) {
                add(
                    fakeNode(cls = RELATIVE_LAYOUT) {
                        add(
                            fakeNode(cls = LINEAR_LAYOUT) {
                                add(fakeNode(text = text, resId = id("iuc"), cls = TEXT_VIEW))
                            },
                        )
                    },
                )
            },
        )
        add(
            fakeNode(cls = LINEAR_LAYOUT, resId = id("j73")) {
                add(
                    fakeNode(cls = RELATIVE_LAYOUT) {
                        add(
                            fakeNode(cls = RELATIVE_LAYOUT, resId = id("j72")) {
                                add(
                                    fakeNode(cls = RELATIVE_LAYOUT) {
                                        add(
                                            fakeNode(cls = LINEAR_LAYOUT) {
                                                add(fakeNode(text = text, resId = id("iuc"), cls = TEXT_VIEW))
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
    }

    private fun row(timeHeader: String?, bubbleOuter: FakeExecutorNode): FakeExecutorNode =
        fakeNode(cls = RELATIVE_LAYOUT, resId = id("cyi"), clickable = true) {
            timeHeader?.let { add(timeHeader(it)) }
            add(bubbleOuter)
        }

    /** 真人入向行（头像在首位；昵称在发送者头部 ViewGroup j77 内，与正文容器 ixb 是叔侄关系）。 */
    fun humanRow(nickname: String, body: String, timeHeader: String? = null, textClickable: Boolean = true): Row {
        val text = fakeNode(text = body, resId = id("ith"), cls = TEXT_VIEW, clickable = textClickable)
        val outer = fakeNode(cls = RELATIVE_LAYOUT, resId = id("ixq")) {
            add(fakeNode(cls = IMAGE_VIEW, resId = id("j3b"), clickable = true))
            add(
                fakeNode(cls = RELATIVE_LAYOUT, resId = id("j3o")) {
                    add(
                        fakeNode(cls = VIEW_GROUP, resId = id("j77"), clickable = true) {
                            add(fakeNode(text = nickname, cls = TEXT_VIEW))
                        },
                    )
                    add(
                        fakeNode(cls = RELATIVE_LAYOUT, resId = id("ixb")) {
                            add(
                                fakeNode(cls = RELATIVE_LAYOUT, resId = id("ixa")) {
                                    add(
                                        fakeNode(cls = LINEAR_LAYOUT, resId = id("ibi")) {
                                            add(
                                                fakeNode(cls = LINEAR_LAYOUT, resId = id("ica"), clickable = true) {
                                                    add(fakeNode(cls = FRAME_LAYOUT, resId = id("j54")) { add(text) })
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                    add(fakeNode(cls = LINEAR_LAYOUT, resId = id("ivp")))
                    add(fakeNode(cls = LINEAR_LAYOUT, resId = id("ixy")))
                    add(fakeNode(cls = FRAME_LAYOUT, resId = id("j6y")))
                    add(fakeNode(cls = FRAME_LAYOUT, resId = id("itb")))
                    add(fakeNode(cls = FRAME_LAYOUT, resId = id("iz9")))
                },
            )
            add(fakeNode(cls = LINEAR_LAYOUT, resId = id("iyc")))
        }
        return Row(row(timeHeader, outer), text)
    }

    /** 机器人入向行（发送者头部 ViewGroup j78 在首位；正文容器 ixa 是其兄弟；无头像）。 */
    fun robotRow(nickname: String, body: String, timeHeader: String? = null, textClickable: Boolean = true): Row {
        val text = fakeNode(text = body, resId = id("ith"), cls = TEXT_VIEW, clickable = textClickable)
        val outer = fakeNode(cls = RELATIVE_LAYOUT, resId = id("ixq")) {
            add(
                fakeNode(cls = VIEW_GROUP, resId = id("j78"), clickable = true) {
                    add(fakeNode(text = nickname, cls = TEXT_VIEW))
                    add(fakeNode(cls = TEXT_VIEW)) // 夹具实证：昵称后还有一个空 TextView
                },
            )
            add(
                fakeNode(cls = RELATIVE_LAYOUT, resId = id("ixa")) {
                    add(
                        fakeNode(cls = LINEAR_LAYOUT, resId = id("ibi")) {
                            add(
                                fakeNode(cls = RELATIVE_LAYOUT) {
                                    add(
                                        fakeNode(cls = LINEAR_LAYOUT, resId = id("itm")) {
                                            add(fakeNode(cls = FRAME_LAYOUT, resId = id("iti")) { add(text) })
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }
        return Row(row(timeHeader, outer), text)
    }

    /** 出向（本机）行：首子节点=内容容器 j3n，头像 j3b 在其后；没有发送者结构/昵称。 */
    fun outgoingRow(body: String, timeHeader: String? = null, textClickable: Boolean = true): Row {
        val text = fakeNode(text = body, resId = id("ith"), cls = TEXT_VIEW, clickable = textClickable)
        val outer = fakeNode(cls = RELATIVE_LAYOUT, resId = id("ixq")) {
            add(
                fakeNode(cls = RELATIVE_LAYOUT, resId = id("j3n")) {
                    add(
                        fakeNode(cls = RELATIVE_LAYOUT, resId = id("iup"), clickable = true) {
                            add(fakeNode(resId = id("izm"), cls = TEXT_VIEW))
                        },
                    )
                    add(
                        fakeNode(cls = LINEAR_LAYOUT, resId = id("ixa")) {
                            add(
                                fakeNode(cls = LINEAR_LAYOUT, resId = id("ibi"), clickable = true) {
                                    add(fakeNode(cls = FRAME_LAYOUT) { add(text) })
                                },
                            )
                        },
                    )
                },
            )
            add(fakeNode(cls = IMAGE_VIEW, resId = id("j3b"), clickable = true))
            add(fakeNode(cls = LINEAR_LAYOUT, resId = id("iyc")))
            add(fakeNode(cls = LINEAR_LAYOUT, resId = id("ixy")))
        }
        return Row(row(timeHeader, outer), text)
    }

    /** 消息列表 `ListView j62`（挂行节点；可滚动）。 */
    fun listView(scrollable: Boolean = true): FakeExecutorNode =
        fakeNode(cls = LIST_VIEW, resId = id("j62"), scrollable = scrollable)
}
