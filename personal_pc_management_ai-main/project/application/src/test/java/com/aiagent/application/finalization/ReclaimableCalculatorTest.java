package com.aiagent.application.finalization;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.aiagent.application.finalization.ReclaimableCalculator.Item;
import com.aiagent.application.finalization.RequestResultView.ByteTotal;
import com.aiagent.core.model.DecisionStatus;

import org.junit.jupiter.api.Test;

class ReclaimableCalculatorTest {

    private static final DecisionStatus CANDIDATE = DecisionStatus.CANDIDATE;

    @Test
    void 상위와_하위가_모두_후보여도_용량을_한_번만_더한다() {
        var calculator = calculator(new Item(1, "C:\\a", 100L, CANDIDATE), new Item(2, "C:\\a\\b", 30L, CANDIDATE));

        assertThat(calculator.reclaimableBytes(1)).isEqualTo(100);
        assertThat(calculator.reclaimableBytes(2)).isEqualTo(30);
        assertThat(calculator.total(CANDIDATE)).isEqualTo(new ByteTotal(100, false));
    }

    @Test
    void 후보_폴더_안의_비후보와_보류_대상은_제외한다() {
        var calculator = calculator(new Item(1, "C:\\a", 100L, CANDIDATE),
                new Item(2, "C:\\a\\b", 30L, DecisionStatus.NOT_CANDIDATE), new Item(3, "C:\\a\\c", 20L, null),
                new Item(4, "C:\\a\\b\\d", 5L, CANDIDATE));

        assertThat(calculator.reclaimableBytes(1)).isEqualTo(55);
        assertThat(calculator.reclaimableBytes(2)).isNull();
        assertThat(calculator.total(CANDIDATE)).isEqualTo(new ByteTotal(55, false));
    }

    @Test
    void 프로그램_제거_용량은_일반_후보와_따로_집계한다() {
        var calculator = calculator(new Item(1, "C:\\a", 100L, DecisionStatus.PROGRAM_REMOVAL_ONLY),
                new Item(2, "C:\\a\\cache", 40L, CANDIDATE));

        assertThat(calculator.total(DecisionStatus.PROGRAM_REMOVAL_ONLY)).isEqualTo(new ByteTotal(60, false));
        assertThat(calculator.total(CANDIDATE)).isEqualTo(new ByteTotal(40, false));
    }

    @Test
    void 확인하지_못한_용량은_단정하지_않는다() {
        var calculator = calculator(new Item(1, "C:\\a", 100L, CANDIDATE), new Item(2, "C:\\a\\b", null, null),
                new Item(3, "C:\\c", 10L, CANDIDATE), new Item(4, "C:\\d", 5L, CANDIDATE), new Item(5, "C:\\d\\e", 9L, null));

        assertThat(calculator.reclaimableBytes(1)).isNull();
        assertThat(calculator.reclaimableBytes(4)).as("하위 합이 상위보다 큰 모순").isNull();
        assertThat(calculator.total(CANDIDATE)).isEqualTo(new ByteTotal(10, true));
    }

    @Test
    void 이름만_비슷한_폴더를_하위로_보지_않는다() {
        var calculator = calculator(new Item(1, "C:\\a", 100L, CANDIDATE), new Item(2, "C:\\ab", 30L, null),
                new Item(3, "C:\\", 500L, CANDIDATE));

        assertThat(calculator.reclaimableBytes(1)).isEqualTo(100);
        assertThat(calculator.reclaimableBytes(3)).isEqualTo(470);
    }

    private static ReclaimableCalculator calculator(Item... items) {
        return new ReclaimableCalculator(List.of(items));
    }
}
