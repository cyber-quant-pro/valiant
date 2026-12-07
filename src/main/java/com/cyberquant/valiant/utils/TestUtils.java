package com.cyberquant.valiant.utils;

import com.cyberquant.valiant.type.*;
import lombok.SneakyThrows;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.apache.commons.collections4.MapUtils;
import org.apache.poi.ss.usermodel.*;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.*;

import static com.cyberquant.valiant.utils.SymbolUtils.product;

/** 从外部参数表加载并按品种缓存回测合约规格，保存当前回放时间供模拟成交使用。 */
public class TestUtils {

    private static Map<String/*product*/,Map<String/*field*/,String>> contractCache = new HashMap<>();

    public static Contract getContract(String symbol) {
        String product = product(symbol);
        Map<String,String> fields = contractCache.get(product);
        if(MapUtils.isEmpty(fields)){
            return null;
        }

        Contract contract = new Contract();
        contract.setSymbol(symbol);
        contract.setExchange(Exchange.valueOf(fields.get("交易所")));
        contract.setLongMarginRatio(Double.parseDouble(fields.get("做多保证金率（按金额）")));
        contract.setShortMarginRatio(Double.parseDouble(fields.get("做空保证金率（按金额）")));
        contract.setSize((int)Double.parseDouble(fields.get("合约乘数")));
        contract.setPriceTick(Double.parseDouble(fields.get("最小跳动")));
        contract.setProduct(Product.FUTURES);
        return contract;
    }

    @SneakyThrows
    public static void fetchAndCacheContracts(){
        final String URL_PATH = "http://openctp.cn/fees.xls"; // 指定路径
        final OkHttpClient client = new OkHttpClient();
        // 发起 HTTP 请求
        Request request = new Request.Builder()
                .url(URL_PATH)
                .get()
                .build();

        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new Exception("Failed to fetch XLS: " + response.code());
            }

            // 解析 XLS 文件
            byte[] xlsBytes = response.body().bytes();
            try (ByteArrayInputStream bais = new ByteArrayInputStream(xlsBytes);
                 Workbook workbook = WorkbookFactory.create(bais)) {
                Sheet sheet = workbook.getSheetAt(0); // 第一个 Sheet

                // 获取表头
                Row headerRow = sheet.getRow(0);
                List<String> headers = new ArrayList<>();
                for (Cell cell : headerRow) {
                    headers.add(getCellValue(cell));
                }

                // 按品种代码聚合
                Map<String, List<Map<String, String>>> symbolDataMap = new HashMap<>();
                Iterator<Row> rowIterator = sheet.iterator();
                if (rowIterator.hasNext()) rowIterator.next(); // 跳过表头

                while (rowIterator.hasNext()) {
                    Row row = rowIterator.next();
                    Map<String, String> rowData = new HashMap<>();
                    for (int i = 0; i < headers.size(); i++) {
                        rowData.put(headers.get(i), getCellValue(row.getCell(i)));
                    }
                    String symbolCode = rowData.get("品种代码");
                    symbolDataMap.computeIfAbsent(symbolCode, k -> new ArrayList<>()).add(rowData);
                }

                // 聚合：按品种代码统计其他字段的出现次数
                Map<String, Map<String, String>> aggregatedData = new HashMap<>();
                for (Map.Entry<String, List<Map<String, String>>> entry : symbolDataMap.entrySet()) {
                    String symbolCode = entry.getKey();
                    List<Map<String, String>> rows = entry.getValue();

                    // 统计每个字段的出现次数
                    Map<String, Map<String, Integer>> fieldValueCounts = new HashMap<>();
                    for (String header : headers) {
                        if (!header.equals("品种代码")) { // 排除品种代码本身
                            fieldValueCounts.put(header, new HashMap<>());
                        }
                    }

                    for (Map<String, String> row : rows) {
                        for (String header : headers) {
                            if (!header.equals("品种代码")) {
                                String value = row.get(header);
                                fieldValueCounts.get(header).merge(value, 1, Integer::sum);
                            }
                        }
                    }

                    // 取出现次数最多的值
                    Map<String, String> aggregatedRow = new HashMap<>();
                    for (String header : headers) {
                        if (!header.equals("品种代码")) {
                            String mostFrequentValue = getMostFrequent(fieldValueCounts.get(header));
                            aggregatedRow.put(header, mostFrequentValue);
                        }
                    }
                    aggregatedData.put(symbolCode, aggregatedRow);
                }
                contractCache.putAll(aggregatedData);
            }
        }
    }

    private static String getCellValue(Cell cell) {
        if (cell == null) return "";
        switch (cell.getCellType()) {
            case STRING: return cell.getStringCellValue();
            case NUMERIC: return DateUtil.isCellDateFormatted(cell)
                    ? cell.getDateCellValue().toString()
                    : String.valueOf(cell.getNumericCellValue());
            case BOOLEAN: return String.valueOf(cell.getBooleanCellValue());
            case FORMULA: return cell.getCellFormula();
            default: return "";
        }
    }

    private static String getMostFrequent(Map<String, Integer> countMap) {
        return countMap.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("");
    }



    private static volatile LocalDateTime replayTime;

    public static void updateTime(LocalDateTime time){
        replayTime = time;
    }

    public static LocalDateTime getTime(){
        return replayTime;
    }

}
