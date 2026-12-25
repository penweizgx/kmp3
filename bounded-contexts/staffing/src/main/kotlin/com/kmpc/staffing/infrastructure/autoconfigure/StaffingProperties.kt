package com.kmpc.staffing.infrastructure.autoconfigure

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * staffing 的配置项（前缀 `kmpc.staffing`）。
 *
 * ## 为什么节点号在这里又出现一次
 *
 * `nodeId` 是雪花 id 的机器位，**同一个部署里所有上下文必须用同一个值**：
 * 不同上下文各配一个值不会立刻报错，但会显著提高跨表 id 撞号的概率
 * （雪花位布局按"节点 + 毫秒 + 序号"划分，节点号相同才谈得上全局唯一）。
 * 组合根统一注入同一个值；本模块单独跑测试时用默认值即可（单实例）。
 */
@ConfigurationProperties(prefix = "kmpc.staffing")
class StaffingProperties {

    /** 雪花 id 节点号（多实例部署必须各自配置；单实例默认 1）。 */
    var nodeId: Long = 1
}
