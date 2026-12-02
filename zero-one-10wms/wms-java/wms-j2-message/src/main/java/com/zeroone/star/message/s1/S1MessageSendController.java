package com.zeroone.star.message.s1;

import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.vo.JsonVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * <p>S1 通知的真实发信端口（{@code POST /message/s1/send}）。</p>
 *
 * <p>为什么需要它：j2-msgmw 侧 outbox 的发信抽象 {@code S1NoticeSender} 在生产里
 * 只有 {@code S1NoopNoticeSender} 一个实现，注释里写着「真正的实现要等
 * wms-j2-message 提供 {@code POST /message/s1/send}」——也就是说 outbox 的
 * SENDING/SENT/DEAD 状态机此前只在空转发下被验证，没有任何一条通知真的离开过本服务。</p>
 *
 * <p>鉴权取<b>服务令牌</b>：调用方是 outbox worker（服务身份），不是人。
 * {@code allowServiceToken = true} 是有意的，且同时保留角色名单——人工触发
 * （补偿时由 S1 主管手工重发）也能走通。</p>
 */
@RestController
@RequestMapping("/message/s1")
@Api(tags = "S1 通知发信")
public class S1MessageSendController {

    @Resource
    private S1MessageSendService service;

    @PostMapping("/send")
    @ApiOperation(value = "发送一条 S1 通知（outbox 的唯一真实出口）")
    @ResourcePermission(roles = {"s1_sup", "s1_cs"})
    @S1HardAuthorize(roles = {"s1_sup", "s1_cs"}, allowServiceToken = true,
            desc = "发送 S1 通知：通道不可用返回 503 供 outbox 退避重试，请求错误返回 400")
    public JsonVO<S1SendResult> send(@RequestBody S1SendRequest request) {
        return JsonVO.success(service.send(request));
    }
}
