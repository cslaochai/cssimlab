package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.journey.MasterDataService.Drug;
import com.cs.simlab.biz.journey.MasterDataService.PriceItem;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DentalJourneyPlannerTest {

    private static final long REGIST_ID = 2137040681208668161L;

    private final List<PriceItem> examPool = List.of(
            item(1, "膝关节正侧位片"),
            item(2, "子宫附件彩超"),
            item(3, "口腔根尖片"),
            item(4, "口腔曲面断层片"),
            item(5, "颌面部CT"),
            item(6, "血常规"),
            item(7, "凝血四项"),
            item(8, "C反应蛋白"),
            item(9, "红细胞沉降率(血沉)"),
            item(10, "甲状腺过氧化物酶抗体"),
            item(11, "肝功能两项(ALT/AST)"));

    private final List<Drug> drugPool = List.of(
            drug(1, "甲巯咪唑片"),
            drug(2, "乳果糖口服溶液"),
            drug(3, "非那雄胺片"),
            drug(4, "苯磺酸氨氯地平片"),
            drug(5, "布洛芬缓释胶囊"),
            drug(6, "复方氯己定含漱液"),
            drug(7, "阿莫西林胶囊"),
            drug(8, "甲硝唑片"));

    @Test
    void pulpitisUsesDentalImageAnalgesicAndRootCanal() {
        String diagnosis = "慢性牙髓炎";

        assertTrue(DentalJourneyPlanner.labs(diagnosis, examPool).isEmpty());

        List<String> inspections = names(DentalJourneyPlanner.inspections(diagnosis, examPool));
        assertTrue(inspections.contains("口腔根尖片"));
        assertFalse(inspections.contains("膝关节正侧位片"));
        assertFalse(inspections.contains("子宫附件彩超"));

        List<String> drugs = drugNames(DentalJourneyPlanner.medications(diagnosis, drugPool));
        assertTrue(drugs.contains("布洛芬缓释胶囊"));
        assertFalse(drugs.contains("甲巯咪唑片"));
        assertFalse(drugs.contains("乳果糖口服溶液"));
        assertFalse(drugs.contains("苯磺酸氨氯地平片"));

        List<DentalJourneyPlanner.ChairProcedure> procedures =
                DentalJourneyPlanner.procedures(REGIST_ID, diagnosis);
        assertEquals(1, procedures.size());
        assertEquals("TRD07", procedures.get(0).itemCode());
        assertEquals("根管", procedures.get(0).toothSurface());
        assertTrue(List.of("36", "46", "37", "47").contains(procedures.get(0).toothCodes()));
    }

    @Test
    void periodontitisUsesPanoramicChlorhexidineAndFullMouthScaling() {
        String diagnosis = "慢性牙周炎";

        assertTrue(DentalJourneyPlanner.labs(diagnosis, examPool).isEmpty());

        List<String> inspections = names(DentalJourneyPlanner.inspections(diagnosis, examPool));
        assertEquals(List.of("口腔曲面断层片"), inspections);

        List<String> drugs = drugNames(DentalJourneyPlanner.medications(diagnosis, drugPool));
        assertEquals(List.of("复方氯己定含漱液"), drugs);

        List<DentalJourneyPlanner.ChairProcedure> procedures =
                DentalJourneyPlanner.procedures(REGIST_ID, diagnosis);
        assertEquals(1, procedures.size());
        assertEquals("TRD01", procedures.get(0).itemCode());
        assertEquals("FULL", procedures.get(0).toothCodes());
    }

    @Test
    void simpleCariesDoesNotPrescribeOralDrugs() {
        String diagnosis = "龋齿";

        assertTrue(DentalJourneyPlanner.medications(diagnosis, drugPool).isEmpty());

        DentalJourneyPlanner.ChairProcedure procedure =
                DentalJourneyPlanner.procedures(REGIST_ID, diagnosis).get(0);
        assertEquals("TRD03", procedure.itemCode());
        assertTrue(List.of("颌面", "近中邻面", "远中邻面", "颊面").contains(procedure.toothSurface()));
    }

    @Test
    void extractionWithInfectionUsesPreoperativeLabsAndAntibioticsOnlyForSurgery() {
        String diagnosis = "阻生齿拔除伴冠周炎";

        List<String> labs = names(DentalJourneyPlanner.labs(diagnosis, examPool));
        assertTrue(labs.contains("血常规"));
        assertTrue(labs.contains("凝血四项"));
        assertTrue(labs.contains("C反应蛋白"));
        assertFalse(labs.contains("红细胞沉降率(血沉)"));
        assertFalse(labs.contains("甲状腺过氧化物酶抗体"));
        assertFalse(labs.contains("肝功能两项(ALT/AST)"));

        List<String> drugs = drugNames(DentalJourneyPlanner.medications(diagnosis, drugPool));
        assertTrue(drugs.contains("复方氯己定含漱液"));
        assertTrue(drugs.contains("阿莫西林胶囊"));
        assertTrue(drugs.contains("甲硝唑片"));

        // 拔牙等有创操作不伪装成普通椅旁洁治/充填，后续走门诊手术申请。
        assertTrue(DentalJourneyPlanner.procedures(REGIST_ID, diagnosis).isEmpty());
    }

    private static PriceItem item(long id, String name) {
        return new PriceItem(id, name, "CODE" + id, BigDecimal.TEN);
    }

    private static Drug drug(long id, String name) {
        return new Drug(id, "DRUG" + id, name, "规格", "盒", "盒", 0);
    }

    private static List<String> names(List<PriceItem> items) {
        return items.stream().map(PriceItem::name).toList();
    }

    private static List<String> drugNames(List<Drug> drugs) {
        return drugs.stream().map(Drug::name).toList();
    }
}
