package com.zeroone.star.outgoodsmanage.service.impl;


import cn.hutool.core.util.StrUtil;
import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.ExcelWriter;
import com.alibaba.excel.write.builder.ExcelWriterBuilder;
import com.alibaba.excel.write.handler.WorkbookWriteHandler;
import com.alibaba.excel.write.metadata.WriteSheet;
import com.alibaba.excel.write.metadata.holder.WriteWorkbookHolder;
import com.alibaba.excel.write.style.HorizontalCellStyleStrategy;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.zeroone.star.outgoodsmanage.entity.MvCus;
import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.outgoodsmanage.mapper.MvCusMapper;
import com.zeroone.star.outgoodsmanage.mapper.WmToDownGoodsMapper;
import com.zeroone.star.outgoodsmanage.s1.ledger.S1TransferLedgerHook;
import com.zeroone.star.outgoodsmanage.service.IWmToDownGoodsService;
import com.zeroone.star.outgoodsmanage.util.ExcelStyleUtils;
import com.zeroone.star.project.components.easyexcel.EasyExcelComponent;
import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import com.zeroone.star.project.dto.PageDTO;
import com.zeroone.star.project.dto.j7.adpick.AdPickExportDTO;
import com.zeroone.star.project.dto.j7.adpick.AdPickModifyBaseDTO;
import com.zeroone.star.project.dto.j7.adpick.AdPickModifyDTO;
import com.zeroone.star.project.dto.j7.adpick.AdPickPageDTO;
import com.zeroone.star.project.dto.j7.downgoods.DownGoodsDTO;
import com.zeroone.star.project.dto.j7.zccheck.CheckListDTO;
import com.zeroone.star.project.query.j7.adpick.AdPickQuery;
import com.zeroone.star.project.query.j7.zccheck.ZcCheckQuery;
import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.event.S1EventProperties;
import com.zeroone.star.project.s1.event.S1EventType;
import com.zeroone.star.project.s1.event.S1OpStateEvent;
import com.zeroone.star.project.s1.event.S1OpsStateEventWriter;
import com.zeroone.star.project.s2.read.DashboardCacheEvictor;
import com.zeroone.star.project.vo.JsonVO;
import com.zeroone.star.project.vo.j7.adPick.AdPickDeatilVO;
import com.zeroone.star.project.vo.j7.adPick.AdPickVO;
import org.apache.poi.ss.usermodel.*;
import com.alibaba.nacos.client.naming.utils.CollectionUtils;
import org.apache.poi.ss.util.CellRangeAddress;
import org.mapstruct.Mapper;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import javax.annotation.Resource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * <p>
 * 商品下架 服务实现类
 * </p>
 *
 * @author rocklin
 * @since 2025-02-23
 */
@Service
public class WmToDownGoodsServiceImpl extends ServiceImpl<WmToDownGoodsMapper, WmToDownGoods> implements IWmToDownGoodsService {

    @Resource
    WmToDownGoodsMapper wmToDownGoodsMapper;
    @Autowired
    private MvCusMapper mvCusMapper;


    @Resource
    EasyExcelComponent easyExcelComponent;

    @Resource
    private S1OpsStateEventWriter s1EventWriter;

    @Resource
    private S1ActorResolver s1ActorResolver;

    @Resource
    private S1EventProperties s1EventProperties;

    /**
     * M2 账本：下架即搬运（{@code TRANSFER_OUT} + {@code TRANSFER_IN}）。
     * 开关默认关闭时钩子静默跳过，不影响下架作业本身。
     */
    @Resource
    private S1TransferLedgerHook s1TransferLedgerHook;

    /**
     * S2 首页读口缓存失效器：下架行变动后让「上架/下架/净余量」等读口提交后重算。
     * 失效失败只让数字短暂偏旧，不能回滚业务，故由失效器内部吞掉异常。
     */
    @Resource
    private DashboardCacheEvictor s2DashboardCacheEvictor;

    @Override
    public JsonVO<AdPickDeatilVO> setectOneDeatil(String id) {
        WmToDownGoods wmToDownGoods = wmToDownGoodsMapper.selectById(id);
        AdPickDeatilVO adPickDeatilVO=new AdPickDeatilVO();
        BeanUtils.copyProperties(wmToDownGoods,adPickDeatilVO);
        return JsonVO.success(adPickDeatilVO);
    }

    @Override
    public JsonVO<PageDTO<AdPickVO>> selectPage(AdPickPageDTO adPickPageDTO) {
        System.out.println("查询参数："+adPickPageDTO);
        IPage<WmToDownGoods> page = new Page<>();
        // S1 M0：pageIndex/pageSize 是 Long 且在 PageDTO 里可空，直接拆箱会在不带分页参数的
        // 请求上抛 NullPointerException（实测 /adpick/query-all 无参时 500）。这里补默认值。
        page.setCurrent(adPickPageDTO.getPageIndex() == null ? 1L : adPickPageDTO.getPageIndex());
        page.setSize(adPickPageDTO.getPageSize() == null ? 10L : adPickPageDTO.getPageSize());
        QueryWrapper<WmToDownGoods> queryWrapper = new QueryWrapper<>();
        // S1 M0：拣货页会把所有筛选框以空串形式提交（?orderId=&goodsName=…），原来用 `!= null`
        // 判断会把 `bin_id_from = ''` 之类的空条件拼进 SQL，把整页数据过滤成 0 行；这里改用
        // 空白判断，空串与纯空白一律视为"未筛选"。
        queryWrapper
                .eq(StrUtil.isNotBlank(adPickPageDTO.getOrderId()), "order_id", adPickPageDTO.getOrderId())
                .eq(StrUtil.isNotBlank(adPickPageDTO.getGoodsId()), "goods_id", adPickPageDTO.getGoodsId())
                .eq(StrUtil.isNotBlank(adPickPageDTO.getGoodsName()), "goods_name", adPickPageDTO.getGoodsName())
                .eq(StrUtil.isNotBlank(adPickPageDTO.getImCusCode()), "im_cus_code", adPickPageDTO.getImCusCode())
                .eq(StrUtil.isNotBlank(adPickPageDTO.getOmBeiZhu()), "om_bei_zhu", adPickPageDTO.getOmBeiZhu())
                .eq(StrUtil.isNotBlank(adPickPageDTO.getCusCode()), "cus_code", adPickPageDTO.getCusCode())
                .eq(StrUtil.isNotBlank(adPickPageDTO.getBinIdTo()), "bin_id_to", adPickPageDTO.getBinIdTo())
                .eq(StrUtil.isNotBlank(adPickPageDTO.getBinIdFrom()), "bin_id_from", adPickPageDTO.getBinIdFrom());
        System.out.println("查询条件："+queryWrapper.getSqlSegment());
        Page<WmToDownGoods> wmToDownGoodsIPage = (Page<WmToDownGoods>) wmToDownGoodsMapper.selectPage(page, queryWrapper);
        List<WmToDownGoods> records = wmToDownGoodsIPage.getRecords();
//
        System.out.println("查询记录数："+records);
//        获取所有号主的编码：
        Set<String> cusCodes = records.stream()
                .map(wmToDownGoods -> wmToDownGoods.getCusCode())
                .collect(Collectors.toSet());
        System.out.println("货主编码："+cusCodes);
//        拿到相关货主的姓名
        // S1 M0：当筛选结果为空时 cusCodes 也是空集合，MyBatis-Plus 仍会拼出 `IN ()`，
        // MySQL 直接报语法错（BadSqlGrammarException，报错点 near '))'），把"没查到数据"
        // 变成 500。空集合时直接跳过这次查询，返回空页。
        List<MvCus> mvCusInfo;
        if (cusCodes.isEmpty()) {
            mvCusInfo = java.util.Collections.emptyList();
        } else {
            QueryWrapper<MvCus> queryMvCusWrapper = new QueryWrapper<>();
            queryMvCusWrapper.in("cus_code", cusCodes);
            System.out.println("测试的sql语句：======="+queryMvCusWrapper.getSqlSegment());
            mvCusInfo = mvCusMapper.selectList(queryMvCusWrapper);
        }
        Map<String, String> cusNames = mvCusInfo
                .stream()
                .collect(Collectors.toMap(MvCus::getCusCode, MvCus::getCusName));

//        把分页查询的WmToDownGoods转化为AdPickVO
        List<AdPickVO> collect = records.stream().map(wmToDownGoods -> {
            AdPickVO adPickVO = new AdPickVO();
            // S1 M0：拣货页「开始拣货」要按下架明细主键上报作业开始（POST /outbound/s1/ops-start
            // entityType=WM_TO_DOWN + entityId），前端拿到的是 AdPickVO。此前该 VO 声明了 id 却
            // 从未赋值，导致页面 row.id 为 undefined、上报被前端 `if (!row.id) continue` 静默跳过。
            adPickVO.setId(wmToDownGoods.getId());
            adPickVO.setOrderId(wmToDownGoods.getOrderId());
            adPickVO.setGoodsId(wmToDownGoods.getGoodsId());
            adPickVO.setGoodsName(wmToDownGoods.getGoodsName());
            adPickVO.setImCusCode(wmToDownGoods.getImCusCode());
            adPickVO.setOmBeiZhu(wmToDownGoods.getOmBeiZhu());
            adPickVO.setGoodsQua(wmToDownGoods.getGoodsQua());
            adPickVO.setGoodsQuaok(wmToDownGoods.getGoodsQuaok());
            adPickVO.setBaseGoodscount(wmToDownGoods.getBaseGoodscount());
            adPickVO.setBaseUnit(wmToDownGoods.getBaseUnit());
            adPickVO.setGoodsProData(wmToDownGoods.getGoodsProData());
            adPickVO.setBinIdFrom(wmToDownGoods.getBinIdFrom());
            adPickVO.setKuWeiBianMa(wmToDownGoods.getKuWeiBianMa());
            adPickVO.setCusCode(wmToDownGoods.getCusCode());
            adPickVO.setCusName(cusNames.get(wmToDownGoods.getCusCode()));
            return adPickVO;
        }).collect(Collectors.toList());
//        创建adpickVO 的page分页
        Page<AdPickVO> adPickVOPage = new Page();
        adPickVOPage.setCurrent(wmToDownGoodsIPage.getCurrent());
        adPickVOPage.setSize(wmToDownGoodsIPage.getSize());
        adPickVOPage.setTotal(wmToDownGoodsIPage.getTotal());
        adPickVOPage.setPages(wmToDownGoodsIPage.getPages());
        adPickVOPage.setRecords(collect);


        return JsonVO.success(PageDTO.create(adPickVOPage));
    }

    // 批量修改下架商品信息
    //
    // 刻意不写 S1 流水：这里改的是 goods_qua（应下架数量，即需求量）与 base_goodscount，
    // 属于单据数量维护，不是「下架作业发生了状态跃迁」。把它记成 DOWN_PICK 事件会产出
    // 一批没有真实作业发生的假样本，直接毒化 M1a 的工时配对。
    @Override
    public int batchUpdateDownGoods(List<DownGoodsDTO> downGoodsDTOList) {
        int rows = wmToDownGoodsMapper.batchUpdateDownGoods(downGoodsDTOList);
        if (rows > 0) {
            // 需求量/数量变动会改变下架统计与净余量口径：提交后失效首页读口缓存。
            s2DashboardCacheEvictor.evictAfterCommit();
        }
        return rows;
    }

    // 下架商品（硬删 wm_to_down_goods）
    //
    // 刻意不写 S1 流水：这是删除动作，删除行无法再作为后续配对样本；且当前没有权威的
    // 「撤销原因」可供落 REVERTED 语义。等 M1a 把撤销链路（谁撤的、撤的原因）补全后再埋。
    @Override
    public int downGoods(List<String> ids) {
        int rows = wmToDownGoodsMapper.downGoods(ids);
        if (rows > 0) {
            // 硬删下架行：下架统计与净余量都会变，提交后失效首页读口缓存。
            s2DashboardCacheEvictor.evictAfterCommit();
        }
        return rows;
    }

    // 删除下架任务（硬删 wm_om_qm_i）
    //
    // 同上，硬删路径不埋点。
    @Override
    public int removeDownGoods(String id) {
        int rows = wmToDownGoodsMapper.deleteDownGoods(id);
        if (rows > 0) {
            // 删除下架任务同样影响统计口径：提交后失效首页读口缓存。
            s2DashboardCacheEvictor.evictAfterCommit();
        }
        return rows;
    }


    //导出下架数据
    @Override
    public ResponseEntity<byte[]> exportDownGoods(List<String> ids) {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        ResponseEntity<byte[]> responseEntity = null;
        try {
            if (ids.size() != 0) {
                //首先将数据从数据库查询出来
                List<WmToDownGoods> wmToDownGoods = wmToDownGoodsMapper.selectBatchIds(ids);
                export("下架任务", outputStream, WmToDownGoods.class, wmToDownGoods);

                HttpHeaders httpHeaders = new HttpHeaders();
                httpHeaders.setContentType(MediaType.parseMediaType("application/vnd.ms-excel"));
                // 设置文件名
                ContentDisposition contentDisposition = ContentDisposition.builder("attachment")
                        .filename("下架任务.xls", java.nio.charset.StandardCharsets.UTF_8)
                        .build();
                httpHeaders.setContentDisposition(contentDisposition);

                byte[] byteArray = outputStream.toByteArray();
                responseEntity = new ResponseEntity<>(byteArray, httpHeaders, HttpStatus.CREATED);


            }
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            try {
                //关闭流
                outputStream.close();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }

        }

        return responseEntity;

    }

    private static final int MAX_COUNT_PER_SHEET = 5000;
    @Resource
    private UserHolder userHolder;


    /**
     * 导出到输出流
     *
     * @param sheetName sheet名称
     * @param os        输出流
     * @param clazz     导出数据类型
     * @param dataList  导出的数据集
     * @param <T>       生成元素实体类类型
     * @throws IOException IO异常
     */
    private <T> void export(String sheetName, OutputStream os, Class<T> clazz, List<T> dataList) throws IOException {
        HorizontalCellStyleStrategy horizontalCellStyleStrategy = new HorizontalCellStyleStrategy(ExcelStyleUtils.getHeadStyle(), ExcelStyleUtils.getContentStyle());

        //通过工具类设置表头样式
        ExcelWriterBuilder builder = EasyExcel.write(os, clazz).registerWriteHandler(
                        new WorkbookWriteHandler() {

                            public void afterWorkbookDispose(WriteWorkbookHolder writeWorkbookHolder) {
                                // 获取当前 Sheet
                                Sheet sheet = writeWorkbookHolder.getWorkbook().getSheetAt(0);

                                // 创建标题行
                                Row titleRow = sheet.createRow(0);
                                Cell titleCell = titleRow.createCell(0);

                                String username = null;
                                try {
                                    UserDTO currentUser = userHolder.getCurrentUser();
                                    username = currentUser.getUsername();
                                } catch (Exception e) {
                                    username = "管理人";
                                }

                                //创建管理人行
                                Row secondRow = sheet.createRow(1);
                                Cell secondCell = secondRow.createCell(0);
                                secondCell.setCellValue("导出人:" + username);

                                //设置第二行的样式
                                CellStyle secondStyle = sheet.getWorkbook().createCellStyle();
                                Font secondFront = sheet.getWorkbook().createFont();
                                secondFront.setFontName("Arial");
                                secondFront.setFontHeightInPoints((short) 10);
                                secondStyle.setFont(secondFront);
                                secondStyle.setAlignment(HorizontalAlignment.RIGHT);
                                secondCell.setCellStyle(secondStyle);

                                // 设置标题内容和样式
                                titleCell.setCellValue("下架任务导出列表");
                                CellStyle titleStyle = sheet.getWorkbook().createCellStyle();
                                Font titleFont = sheet.getWorkbook().createFont();
                                titleFont.setFontName("Arial");
                                titleFont.setBold(true); // 加粗
                                titleFont.setFontHeightInPoints((short) 12); // 字体大小
                                titleStyle.setFont(titleFont);
                                titleStyle.setAlignment(HorizontalAlignment.CENTER); // 居中
                                titleCell.setCellStyle(titleStyle);

                                // 合并单元格（如果需要）
                                sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 27)); // 合并第 1 行的第 1 列到第 28 列
                                sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 27));


                            }
                        }
                )

                .registerWriteHandler(horizontalCellStyleStrategy);


        ExcelWriter writer = builder.build();
        //计算总页数
        int sheetCount = dataList.size() / MAX_COUNT_PER_SHEET;
        sheetCount = dataList.size() % MAX_COUNT_PER_SHEET == 0 ? sheetCount : sheetCount + 1;
        //循环构建分页


        for (int i = 0; i < sheetCount; i++) {
            //创建一个页签
            WriteSheet sheet = new WriteSheet();
            sheet.setSheetNo(i);
            sheet.setSheetName(sheetName + (i + 1));
            //设置数据起始位置
            int start = i * MAX_COUNT_PER_SHEET;
            int end = (i + 1) * MAX_COUNT_PER_SHEET;
            end = Math.min(end, dataList.size());

            //从第三行开始写数据
            sheet.setRelativeHeadRowIndex(2);

            //写入数据到页签
            writer.write(dataList.subList(start, end), sheet);


        }
        writer.finish();
        os.close();
    }

    @Autowired
    MsZcCheckMapper msZcCheckMapper;

    /**
     * 装车复核分页+条件查询
     * @param query 查询条件
     * @return PageDTO<CheckListDTO> 查询结果
     */
    @Override
    public PageDTO<CheckListDTO> queryAll(ZcCheckQuery query) {
        //分页对象
        Page<WmToDownGoods> page = new Page<>(query.getPageIndex(), query.getPageSize());
        //查询条件
        QueryWrapper<WmToDownGoods> wrapper = new QueryWrapper<>();
        if(StrUtil.isNotBlank(query.getOrderId())){
            wrapper.like("order_id", query.getOrderId());
        }
        if(StrUtil.isNotBlank(query.getGoodsId())){
            wrapper.like("goods_id", query.getGoodsId());
        }
        if(StrUtil.isNotBlank(query.getGoodsName())){
            wrapper.like("goods_name", query.getGoodsName());
        }
        if(StrUtil.isNotBlank(query.getImCusCode())){
            wrapper.like("im_cus_code", query.getImCusCode());
        }
        if(StrUtil.isNotBlank(query.getOmBeiZhu())){
            wrapper.like("om_bei_zhu", query.getOmBeiZhu());
        }
        if(StrUtil.isNotBlank(query.getBinIdFrom())){
            wrapper.like("bin_id_from", query.getBinIdFrom());
        }
        if(StrUtil.isNotBlank(query.getKuWeiBianMa())){
            wrapper.like("ku_wei_bian_ma", query.getKuWeiBianMa());
        }
        if(StrUtil.isNotBlank(query.getCusCode())){
            wrapper.like("cus_code", query.getCusCode());
        }
        if(StrUtil.isNotBlank(query.getBinIdTo())){
            wrapper.like("bin_id_to", query.getBinIdTo());
        }
        //查询结果
        Page<WmToDownGoods> ps = baseMapper.selectPage(page, wrapper);
        return PageDTO.create(ps, msZcCheckMapper::WmToDownGoodsToCheckListDTO);
    }


    /**
     * 修改单条拣货单：这是下架（拣货）作业的真实写入点。
     *
     * <p>写入的 {@code goods_quaok}（实际完成数量）与 {@code down_sta}（下架状态）就是作业结果本身，
     * 因此在这里落 {@code DOWN_PICK} 流水。但更新语句按 {@code (goods_name, im_cus_code)} 定位，
     * 一次可能命中多行、且无条件写 {@code update_date = NOW()}，所以必须先用
     * {@link WmToDownGoodsMapper#selectByGoodsAndOrderForUpdate} 加行锁读出 before，
     * 只对「提交值确实和 before 不同」的行写事件。</p>
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean modifyAdPick(AdPickModifyDTO adPickModifyDTO) {
        if (adPickModifyDTO == null) {
            return false;
        }
        List<AdPickModifyBaseDTO> targets = Collections.<AdPickModifyBaseDTO>singletonList(adPickModifyDTO);
        List<WmToDownGoods> beforeRows = wmToDownGoodsMapper.selectByGoodsAndOrderForUpdate(targets);
        int affectedRows = wmToDownGoodsMapper.updateByGoodsAndOrder(adPickModifyDTO);
        appendDownPickEvents(beforeRows, targets);
        return affectedRows > 0;
    }

    /**
     * 批量修改拣货单：同为下架作业的真实写入点，埋点口径见 {@link #modifyAdPick(AdPickModifyDTO)}。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean modifyAdPickList(List<AdPickModifyBaseDTO> dtos) {
        if (CollectionUtils.isEmpty(dtos)) {
            return false;
        }
        // 先加锁读 before，再批量更新，最后只为真实跃迁落流水
        List<WmToDownGoods> beforeRows = wmToDownGoodsMapper.selectByGoodsAndOrderForUpdate(dtos);
        // 执行批量更新
        int totalRows = wmToDownGoodsMapper.updateBatchByGoodsAndOrder(dtos);
        appendDownPickEvents(beforeRows, dtos);
        return totalRows >= dtos.size();
    }

    /**
     * 为真实发生跃迁的下架明细写 {@code DOWN_PICK} 流水。
     *
     * <p>「跃迁」的判定口径：{@code goods_quaok}、{@code down_sta}、{@code base_goodscount}
     * 三者中至少一项，提交后的解析值（未提交则沿用 before）与 before 不同。
     * 三者全等则说明是重复提交，不写事件——这是避免假样本的关键一步。</p>
     *
     * <p>为什么把结果指纹拼进 {@code bizSeq}：{@code down_sta} 是无枚举约束的
     * {@code varchar(32)}，值完全由调用方传入，代码库里也没有任何地方为「下架完成」定义字面量。
     * 因此这里只断言「发生了作业结果跃迁」，不断言「已下架完成」；把跃迁后的真实取值
     * 落到 {@code biz_key_raw} 尾段留档，既能让后续口径核验有据可查，也能避免
     * 「同一行先置 A 再置 B」时第二次被唯一键误判成重复上报而丢弃。</p>
     *
     * <p><b>M2 账本</b>：同一个「真实跃迁」判定之后追加一次搬运记账（{@code TRANSFER_OUT} +
     * {@code TRANSFER_IN}），但<b>只在该行的基本单位数量真的变了时才搬</b>。事件层把
     * {@code down_sta} 单独变化也当成真实跃迁（那是作业状态留档），而库存搬运必须看数量：
     * {@code afterBaseGoodscount} 在未提交时沿用 before 值，若照它搬运，一次纯状态跃迁
     * 就会把整批货搬进在途桶。记账与事件同事务：第二条流水抛异常会把事件、业务 UPDATE
     * 一起回滚。</p>
     *
     * @param beforeRows 加锁读出的下架明细（更新前）
     * @param dtos       本次提交的定位键与目标值
     * @return 实际写入的事件条数（重复提交、开关关闭、降级丢弃均不计入）
     */
    private int appendDownPickEvents(List<WmToDownGoods> beforeRows, List<AdPickModifyBaseDTO> dtos) {
        if (beforeRows == null || beforeRows.isEmpty() || dtos == null || dtos.isEmpty()) {
            return 0;
        }
        Map<String, AdPickModifyBaseDTO> targetByPair = new HashMap<>();
        for (AdPickModifyBaseDTO dto : dtos) {
            if (dto == null || StrUtil.isBlank(dto.getGoodsName()) || StrUtil.isBlank(dto.getImCusCode())) {
                continue;
            }
            targetByPair.put(pairKey(dto.getGoodsName(), dto.getImCusCode()), dto);
        }
        if (targetByPair.isEmpty()) {
            return 0;
        }

        String warehouseCode = resolveWarehouse();
        int written = 0;
        for (WmToDownGoods row : beforeRows) {
            if (row == null || StrUtil.isBlank(row.getId())) {
                continue;
            }
            AdPickModifyBaseDTO dto = targetByPair.get(pairKey(row.getGoodsName(), row.getImCusCode()));
            if (dto == null) {
                continue;
            }
            String afterGoodsQuaok = StrUtil.isBlank(dto.getGoodsQuaok()) ? row.getGoodsQuaok() : dto.getGoodsQuaok();
            String requestedDownSta = requestedDownSta(dto);
            String afterDownSta = StrUtil.isBlank(requestedDownSta) ? row.getDownSta() : requestedDownSta;
            String afterBaseGoodscount = StrUtil.isBlank(dto.getBaseGoodscount())
                    ? row.getBaseGoodscount() : dto.getBaseGoodscount();
            if (StrUtil.equals(afterGoodsQuaok, row.getGoodsQuaok())
                    && StrUtil.equals(afterDownSta, row.getDownSta())
                    && StrUtil.equals(afterBaseGoodscount, row.getBaseGoodscount())) {
                // 重复提交同样的值，没有真实跃迁
                continue;
            }

            int attemptSeq = s1EventWriter.nextAttemptSeq(
                    warehouseCode, S1EventType.EntityType.WM_TO_DOWN, row.getId(), S1EventType.Stage.DOWN_PICK);
            S1OpStateEvent event = S1OpStateEvent.builder()
                    .warehouseCode(warehouseCode)
                    .stage(S1EventType.Stage.DOWN_PICK)
                    .action(S1EventType.Action.COMPLETED)
                    .entityType(S1EventType.EntityType.WM_TO_DOWN)
                    .entityId(row.getId())
                    .orderId(row.getOrderId())
                    .cusCode(row.getCusCode())
                    .operatorId(s1ActorResolver.currentUserKey())
                    .attemptSeq(attemptSeq)
                    .bizSeq("ds=" + StrUtil.nullToEmpty(afterDownSta) + "|qk=" + StrUtil.nullToEmpty(afterGoodsQuaok))
                    .totalQty(parseDecimal(afterBaseGoodscount))
                    .occurredAt(LocalDateTime.now())
                    .build();
            if (s1EventWriter.append(event) == S1OpsStateEventWriter.Outcome.WRITTEN) {
                written++;
            }

            // M2 账本：只有「基本单位数量真的变了」才搬运。事件层把 down_sta 单独变化也算真实跃迁
            // （那是作业状态留档），但库存搬运必须看数量：afterBaseGoodscount 在未提交时沿用
            // before 值，若照它搬运，一次纯状态跃迁就会把整批货搬进在途桶。
            boolean qtyChanged = !StrUtil.equals(afterBaseGoodscount, row.getBaseGoodscount());
            if (qtyChanged) {
                // 与事件同事务：第二条流水抛异常会把事件、业务 UPDATE 一起回滚。
                s1TransferLedgerHook.afterDownPick(row, afterBaseGoodscount, s1ActorResolver.currentUserKey());
            }
        }
        return written;
    }

    /**
     * 取出本次提交的目标 {@code down_sta}。
     *
     * <p>为什么只认子类：{@code down_sta} 只声明在 {@link AdPickModifyDTO} 上，
     * 基类 {@link AdPickModifyBaseDTO} 没有该字段；而批量更新语句
     * {@code updateBatchByGoodsAndOrder} 也<b>根本不会写 down_sta</b>。
     * 若在这里假装基类也能带状态，就会在批量路径上产出一条「状态跃迁」的假事件。
     * 因此批量路径的 down_sta 恒视为未提交。</p>
     */
    private String requestedDownSta(AdPickModifyBaseDTO dto) {
        if (dto instanceof AdPickModifyDTO) {
            return ((AdPickModifyDTO) dto).getDownSta();
        }
        return null;
    }

    /**
     * 定位键拼接。用 {@code \u0000} 做分隔符，避免商品名里出现普通分隔符（如 {@code -}、{@code |}）
     * 造成两对不同键拼成同一个字符串。
     */
    private String pairKey(String goodsName, String imCusCode) {
        return StrUtil.nullToEmpty(goodsName) + '\u0000' + StrUtil.nullToEmpty(imCusCode);
    }

    private String resolveWarehouse() {
        String configured = s1EventProperties.getWarehouse();
        return StrUtil.isBlank(configured) ? "W01" : configured;
    }

    private BigDecimal parseDecimal(String raw) {
        String text = StrUtil.trimToNull(raw);
        if (text == null) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
    @Override
    public List<AdPickExportDTO> queryExportData(List<AdPickQuery> queries) {
        List<AdPickExportDTO> adPickExportDTOS = new ArrayList<>();
        for (AdPickQuery query : queries) {
            // 1. 参数校验
            if (query == null) {
                throw new IllegalArgumentException("查询参数不能为空");
            }
            // 2. 执行动态查询
            List<AdPickExportDTO> adPickExportDTO = wmToDownGoodsMapper.selectExportData(query);
            for (AdPickExportDTO dto : adPickExportDTO) {
                adPickExportDTOS.add(dto);
            }
        }
        return adPickExportDTOS;
    }
}

/**
 * <p>
 *  描述：转换 复刻数据库Entity -> 复刻列表DTO
 * </p>
 *
 * @author keyuan
 * @since 2025-02-28
 */
@Mapper(componentModel = "spring")
interface MsZcCheckMapper {
    /**
     * 将WmToDownGoods转换为CheckListDTO
     *
     * @param wmToDownGoods 源对象
     * @return 转换后的对象
     */
    CheckListDTO WmToDownGoodsToCheckListDTO(WmToDownGoods wmToDownGoods);
}
