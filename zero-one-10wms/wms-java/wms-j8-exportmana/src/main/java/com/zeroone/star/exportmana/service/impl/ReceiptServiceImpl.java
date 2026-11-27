package com.zeroone.star.exportmana.service.impl;

import cn.hutool.core.date.DateTime;
import com.alibaba.excel.EasyExcel;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.zeroone.star.exportmana.entity.Receipt;
import com.zeroone.star.exportmana.mapper.MsReceiptMapper;
import com.zeroone.star.exportmana.mapper.ReceiptMapper;
import com.zeroone.star.exportmana.service.ReceiptService;
import com.zeroone.star.project.components.easyexcel.EasyExcelComponent;
import com.zeroone.star.project.components.easyexcel.ExcelReadListener;
import com.zeroone.star.project.dto.PageDTO;
import com.zeroone.star.project.dto.j8.shipmentmana.receiptmana.ReceiptBaseDTO;
import com.zeroone.star.project.dto.j8.shipmentmana.receiptmana.ReceiptDeleteDTO;
import com.zeroone.star.project.dto.j8.shipmentmana.receiptmana.ReceiptListDTO;
import com.zeroone.star.project.dto.j8.shipmentmana.receiptmana.ReceiptPutDTO;
import com.zeroone.star.project.query.j8.shipmentmana.receiptmana.ReceiptQuery;
import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.event.S1EventType;
import com.zeroone.star.project.s1.event.S1OpStateEvent;
import com.zeroone.star.project.s1.event.S1OpsStateEventWriter;
import lombok.SneakyThrows;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.Resource;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * <p>
 * 回单 服务实现类
 * </p>
 *
 * <p>
 * S1 Day 0 改造要点：
 * </p>
 * <ul>
 *     <li><b>实体表是 {@code wm_notice_conf}</b>，因此埋点 {@code entity_type} 记
 *     {@code WM_NOTICE_CONF}。这是本类与 {@code ManyReceiptsServiceImpl} 的关键区别——
 *     后者的实体表是 {@code wm_om_notice_h}，记 {@code WM_OM_NOTICE}。
 *     两者混记会让「在途库存 vs 已回单」的对账口径直接对不上。</li>
 *     <li>回单新增是 S1 流水里<b>库存真正离仓的唯一终态时点</b>（{@code DEDUCT}），
 *     所以这里必须留痕；更新与删除只是数据维护，不产生状态跃迁，不埋点。</li>
 *     <li>补 {@code @Transactional}：原来逐条自动提交，批量导入中途失败会留下半截数据，
 *     且流水与业务无法同进同退。</li>
 * </ul>
 *
 * @author asta
 * @since 2025-02-27
 */
@Service
public class ReceiptServiceImpl extends ServiceImpl<ReceiptMapper, Receipt> implements ReceiptService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReceiptServiceImpl.class);

    @Resource
    MsReceiptMapper ms;

    @Resource
    EasyExcelComponent ee;

    @Resource
    private S1OpsStateEventWriter s1EventWriter;

    @Resource
    private S1ActorResolver s1ActorResolver;

    @Override
    public PageDTO<ReceiptListDTO> getReceipt(ReceiptQuery query) {
        Page<Receipt> receiptPage = baseMapper.selectByQuery(query);
        return PageDTO.create(receiptPage, ms::toReceiptListDTO);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int addReceipt(ReceiptBaseDTO dto) {
        Receipt receipt = ms.ReceiptBaseDTOtoReceipt(dto);
        int rows = baseMapper.insert(receipt);
        if (rows > 0) {
            appendReceiptEvent(receipt);
        }
        return rows;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int updateReceipt(ReceiptPutDTO dto) {
        Receipt receipt = ms.ReceiptPutDTOtoReceipt(dto);
        return baseMapper.updateById(receipt);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int deleteReceipt(ReceiptDeleteDTO dto) {
        return baseMapper.deleteById(dto.getId());
    }

    @SneakyThrows
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int importExcel(MultipartFile file) {
        //读取文件数据
        InputStream in = file.getInputStream();
        ExcelReadListener<ReceiptListDTO> listener = new ExcelReadListener<>();
        EasyExcel.read(in, ReceiptListDTO.class,listener).sheet().doRead();
        List<ReceiptListDTO> dataList = listener.getDataList();
        //写入数据到数据库
        int affList = 0;//插入数据条数
        for (ReceiptListDTO i : dataList) {
            Receipt receipt = ms.ReceiptListDTOtoReceipt(i);
            int aff = baseMapper.insert(receipt);
            affList += aff;
            // 每一行回单都是一次真实的回单落账，逐行留痕，与手工新增口径一致
            if (aff > 0) {
                appendReceiptEvent(receipt);
            }
        }
        return affList;
    }

    @SneakyThrows
    @Override
    public ResponseEntity<byte[]> exportExcel() {
        //获取导出数据
        List<Receipt> res = baseMapper.selectAll();
        List<ReceiptListDTO> data = new ArrayList<>();
        res.forEach(i->data.add(ms.toReceiptListDTO(i)));
        //导出到输出流
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ee.export("回单管理",out, ReceiptListDTO.class,data);
        //响应文件数据
        String filename = "receipt-"+ DateTime.now().toString("yyyyMMddHHmmssS")+".xlsx";
        HttpHeaders headers= new HttpHeaders();
        headers.setContentDispositionFormData("attachment",filename);
        headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        ResponseEntity<byte[]> result = new ResponseEntity<>(out.toByteArray(), headers, HttpStatus.CREATED);
        out.close();
        return result;
    }

    /**
     * 上报一条 RETURN_RECEIPT / COMPLETED 事件。
     * <p>
     * 主键缺失时跳过：{@code biz_key_hash} 依赖实体主键，
     * 主键为空会让所有同类事件撞进同一个 hash，反而制造假的幂等。
     * 这种情况只可能是 mapper 未回填主键（配置问题），记 debug 便于排查，
     * 不因此让回单业务失败。
     * </p>
     */
    private void appendReceiptEvent(Receipt receipt) {
        if (receipt == null || receipt.getId() == null || receipt.getId().isEmpty()) {
            LOGGER.debug("[S1Event] 回单主键为空，跳过 RETURN_RECEIPT 埋点：wmNoticeId={}",
                    receipt == null ? null : receipt.getWmNoticeId());
            return;
        }
        S1OpStateEvent event = S1OpStateEvent.builder()
                .stage(S1EventType.Stage.RETURN_RECEIPT)
                .action(S1EventType.Action.COMPLETED)
                .entityType(S1EventType.EntityType.WM_NOTICE_CONF)
                .entityId(receipt.getId())
                .orderId(receipt.getWmNoticeId())
                .cusCode(receipt.getCusCode())
                .operatorId(s1ActorResolver.currentUserKey())
                .build();
        s1EventWriter.append(event);
    }
}
