#pragma once
#ifndef _WV_STORE_MAPPER_
#define _WV_STORE_MAPPER_

#include "Mapper.h"
#include "../../domain/do/WvDO.h"

/**
 * 示例表字段匹配映射
 */
class WvStoreMapper : public Mapper<WvDO>
{
public:
	WvDO mapper(ResultSet* resultSet) const override
	{
		WvDO data;
		data.setBinStore(resultSet->getString(1));
		data.setBinId(resultSet->getString(2));
		data.setZnode(resultSet->getString(3));
		data.setXnode(resultSet->getString(4));
		data.setYnode(resultSet->getString(5));
		// 占用数 >1 视为满储位（红），否则可用（绿）；颜色在映射器里推导，
		// 避免把 if() 表达式放进 SELECT 触发 mysqlcppconn 9 的准备语句崩溃。
		string tincount = resultSet->getString(6);
		data.setTincount(tincount);
		data.setColour(string("0") != tincount ? "red" : "green");
		return data;
	}
};



#endif // !_WV_STORE_MAPPER_