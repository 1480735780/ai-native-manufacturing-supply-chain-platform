package com.zeroone.star.project.s1.authorize;

import java.util.List;

/** 执行端点请求参数实现此接口，切面据此计算并比对目标范围哈希。 */
public interface S1ExecGrantRequestScope {

    String getWarehouse();

    List<String> getCusCodes();

    List<String> getEntityIds();
}
