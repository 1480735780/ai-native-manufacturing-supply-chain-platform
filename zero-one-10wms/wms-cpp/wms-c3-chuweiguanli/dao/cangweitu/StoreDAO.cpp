#include "stdafx.h"
#include "StoreDAO.h"
#include "StoreMapper.h"
#include <sstream>

std::string StoreDAO::queryConditionBuilder(const HuoQuCangWeiShuJuQuery::Wrapper& query, SqlParams& params)
{
	stringstream sqlCondition;
	sqlCondition << " WHERE 1=1";
	if (query->bin_store) {

		sqlCondition << " AND md.bin_store=?";
		SQLPARAMS_PUSH(params, "s", std::string, query->bin_store.getValue(""));
	}
	if (query->bin_id) {

		sqlCondition << " AND md.ku_wei_bian_ma=?";
		SQLPARAMS_PUSH(params, "s", std::string, query->bin_id.getValue(""));
	}
	if (query->znode) {

		sqlCondition << " AND md.znode=?";
		SQLPARAMS_PUSH(params, "s", std::string, query->znode.getValue(""));
	}
	if (query->xnode) {

		sqlCondition << " AND cast(ifnull(md.xnode,0) AS unsigned)<=cast(? AS unsigned) ";
		SQLPARAMS_PUSH(params, "s", std::string, query->xnode.getValue(""));
	}
	if (query->ynode) {

		sqlCondition << " AND cast(ifnull(md.ynode,0) AS unsigned)<=cast(? AS unsigned) ";
		SQLPARAMS_PUSH(params, "s", std::string, query->ynode.getValue(""));
	}
	return sqlCondition.str();
}

std::list<WvDO> StoreDAO::selectWithPage(const HuoQuCangWeiShuJuQuery::Wrapper& query)
{
	SqlParams params;
	// 单表 + 派生表一次性统计占用数，避免在 SELECT 里写相关子查询（大表会退化成 N 次扫描）。
	string sql =
		"SELECT md.bin_store, md.ku_wei_bian_ma AS binid, "
		"ifnull(md.znode,0) AS znode, ifnull(md.xnode,0) AS xnode, ifnull(md.ynode,0) AS ynode, "
		"ifnull(ws.cnt,0) AS tincount "
		"FROM md_bin md "
		"LEFT JOIN (SELECT ku_wei_bian_ma, COUNT(0) AS cnt FROM wv_stock "
		"WHERE ifnull(goods_qua,0)<>0 GROUP BY ku_wei_bian_ma) ws "
		"ON ws.ku_wei_bian_ma = md.ku_wei_bian_ma ";
	sql += queryConditionBuilder(query, params);
	// 仓位图一次最多画 1000 个格子；固定上限防止误查全库。
	sql += " LIMIT 1000";
	WvStoreMapper mapper;
	return sqlSession->executeQuery<WvDO>(sql, mapper, params);
}
