#include "stdafx.h"
#include "TuopanController.h"
#include "../../service/tuopandingyi/TuopanService.h"
#include "../../domain/vo/tuopandingyi/TuopanVO.h"




TuopanPageJsonVO::Wrapper TuopanController::execQueryTuopan(const TuopanQuery::Wrapper& query, const PayloadDTO& payload)
{
	// 定义一个Service
	TuopanService service;
	// 查询数据
	auto result = service.listAll(query);
	// 响应结果
	auto jvo = TuopanPageJsonVO::createShared();
	jvo->success(result);
	return jvo;
}

StringJsonVO::Wrapper TuopanController::execModifyTuopan(const TuopanDTO::Wrapper& dto)
{
	// 定义返回数据对象
	auto jvo = StringJsonVO::createShared();
	// 参数校验
	if (!dto->id )
	{
		jvo->init(String(-1), RS_PARAMS_INVALID);
		return jvo;
	}
	// 定义一个Service
	TuopanService service;
	// 执行数据修改
	if (service.updateData(dto)) {
		jvo->success(dto->id);
	}
	else
	{
		jvo->fail(dto->id);
	}
	// 响应结果
	return jvo;
}

StringJsonVO::Wrapper TuopanController::execRemoveTuopan(const String& id)
{
	// 定义返回数据对象
	auto jvo = StringJsonVO::createShared();
	// 参数校验：路径参数缺失时按参数非法处理
	if (!id || id->empty())
	{
		jvo->init(String(-1), RS_PARAMS_INVALID);
		return jvo;
	}
	// 服务层按批量删除设计，这里把路径中的单个 id 包成列表，保持既有接口不变
	auto idList = oatpp::List<oatpp::String>::createShared();
	idList->push_back(id);

	// 定义一个Service
	TuopanService service;

	// 执行数据删除
	if (service.removeData(idList))
	{
		jvo->init(id, RS_SUCCESS);
	}
	else
	{
		jvo->init(id, RS_FAIL);
	}

	// 响应结果
	return jvo;
}
