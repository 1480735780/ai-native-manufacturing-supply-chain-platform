#include "stdafx.h"
#include "chuweixaingxixinxidaorudaochuCONTROLLER.h"
#include "../../service/chuweidingyi/xaingxixinxiSERVICE.h"
#include "ServerInfo.h"
#include "NacosClient.h"
#include "FastDfsClient.h"
#include "SimpleDateTimeFormat.h"
#include "../../../lib-common/include/ExcelComponent.h"
//详细
//																	
//xiangxixinxiJsonVO::Wrapper apixiangxixinxi::execXiangXiXinXiZhanShi(const xiangxixinxiQUERY::Wrapper& weiyiid)
//{
//	// 定义一个Service
//	xiangxixinxiSERVICE service;
//	// 查询数据
//	auto result = service.getById(weiyiid);
//	// 响应结果
//	auto jvo = xiangxixinxiJsonVO::createShared();
//	jvo->success(result);
//	
//	return jvo;
//
//}

//查询详细数据
xiangxixinxiJsonVO::Wrapper apixiangxixinxi::execXiangXiXinXiZhanShi(const xiangxixinxiQUERY::Wrapper& query, const PayloadDTO& payload)
{
	// 定义一个Service
	xiangxixinxiSERVICE service;
	// 查询数据
	auto result = service.getById(query);
	// 响应结果
	auto jvo = xiangxixinxiJsonVO::createShared();
	jvo->success(result);
	
	return jvo;
	
}



//导出储位----文件下载---直接返回 Excel 文件流（不再依赖 DFS 文件服务）
std::shared_ptr<oatpp::web::server::api::ApiController::OutgoingResponse> apixiangxixinxi::execDaoChuChuWei(const daochuchuweiDTO::Wrapper& id_zhi)
{
	//	Service层
	xiangxixinxiSERVICE service;
	auto buff = service.daochuchuweiCONTROLLER(id_zhi->biaoshi);
	if (buff.empty()) {
		return createResponse(Status::CODE_404, "File Not Found");
	}
	//	生成响应内容
	string content((const char*)buff.data(), buff.size());
	//	生成响应头
	auto response = createResponse(Status::CODE_200, content);
	//	设置响应头信息
	response->putHeader("Content-Disposition", "attachment; filename=chuwei-detail.xlsx");
	response->putHeader("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
	return response;
}





//储位导入--单文件
StringJsonVO::Wrapper apixiangxixinxi::execDaoRuWenJianOne(std::shared_ptr<IncomingRequest> request, const PayloadDTO& payload)
{

	//  初始化-----容器名字，读取容器变量名
	API_MULTIPART_INIT(container, reader);

	//  配置读取器----------读取器，-1默认读取全部
	API_MULTIPART_CONFIG_MEMO_DEFAULT(reader, -1);

	//  读取数据
	request->transferBody(&reader);

	int con = container->count();
	
	// 汇总所有文件与所有行的导入结果，避免只返回最后一行
	int totalRows = 0;
	int failedRows = 0;
	int firstFailedRow = 0;

	for (int file_i = 0; file_i < con; file_i++)
	{
		string filename = "file";
		filename += std::to_string(file_i);
	
		
		//解析数据
		/* 获取文件数据 */
		API_MULTIPART_PARSE_FILE_FIELD(container, filename, file);


		std::vector<std::vector<std::string>> data = ExcelComponent::readIntoVector(file->c_str(), file->size(), ZH_WORDS_GETTER("bin.xlsx.sheet.s1"));

		int i = 0;
		for (auto& row : data) {
			if (i > 2)
			{
				//创建dto类型接收数据
				auto jsdto = xiangxixinxiDTO::createShared();
				//dto设置数据

				jsdto->cangku = row[0];
				jsdto->bianma = row[1];
				jsdto->tiaoma = row[2];
				jsdto->leixing = row[3];
				jsdto->shuxing = row[4];
				jsdto->chanpinshuxing = row[5];
				jsdto->shangjiacixu = row[6];
				jsdto->quhuocixu = row[7];
				jsdto->kehu = row[8];
				jsdto->zuidamianji = row[9];
				jsdto->tiji = row[10];
				jsdto->zhongliang = row[11];
				jsdto->mianji = row[12];
				jsdto->zuidatiji = row[13];
				jsdto->zuidazhongliang = row[14];
				jsdto->zuidatuopan = row[15];
				jsdto->chang = row[16];
				jsdto->kuan = row[17];
				jsdto->gao = row[18];
				jsdto->tingyong = row[19];
				jsdto->beizhu = row[20];
				jsdto->beizhu1 = row[21];
				jsdto->beizhu2 = row[22];
				jsdto->dongxian = row[23];
				jsdto->ID = row[24];
				jsdto->x = row[25];
				jsdto->y = row[26];
				jsdto->z = row[27];


				//service传输数据
				xiangxixinxiSERVICE sev;
				++totalRows;
				string rowResult = sev.addchuweiSERVICE(jsdto, payload);
				if (rowResult.empty())
				{
					++failedRows;
					if (firstFailedRow == 0)
					{
						firstFailedRow = i + 1;
					}
				}
			}
			i++;
		}
	}
	// 只要有任一环节写入失败就显式失败，不再用空响应体掩盖部分失败
	if (failedRows > 0)
	{
		auto jvo = StringJsonVO::createShared();
		string msg = "import failed: total=" + std::to_string(totalRows)
			+ ", failed=" + std::to_string(failedRows)
			+ ", firstFailedRow=" + std::to_string(firstFailedRow);
		jvo->init(String(""), ResultStatus(msg, 9999));
		return jvo;
	}
	auto jvo = StringJsonVO::createShared();
	jvo->success(String(std::string("OK, imported rows=") + std::to_string(totalRows)));
	return jvo;
}





