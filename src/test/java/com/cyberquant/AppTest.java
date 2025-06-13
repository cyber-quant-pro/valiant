package com.cyberquant;


import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.utils.FileUtils;
import org.junit.Test;

import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.List;

/**
 * Unit test for simple App.
 */
public class AppTest {


    /**
     * Rigourous Test :-)
     */
    @Test
    public void load() throws InterruptedException {
        List<Bar> bars = FileUtils.load("C:\\Users\\29002\\IdeaProjects\\valiant\\src\\test\\resources\\FG509.CZCE.csv", BarType.MINUTE);
        System.out.println(1);
    }


    @Test
    public void append(){
        List<Bar> bars = FileUtils.load("C:\\Users\\29002\\IdeaProjects\\valiant\\src\\test\\resources\\FG509.CZCE.csv", BarType.MINUTE);
        FileUtils.append("C:\\Users\\29002\\IdeaProjects\\valiant\\src\\test\\resources\\xxxc.csv",bars.getFirst());
        System.out.println(1);

    }

    @Test
    public void override(){
        List<Bar> bars = FileUtils.load("C:\\Users\\29002\\IdeaProjects\\valiant\\src\\test\\resources\\FG509.CZCE.csv", BarType.MINUTE);

        bars = FileUtils.load("C:\\Users\\29002\\IdeaProjects\\valiant\\src\\test\\resources\\FG509.CZCE.csv", BarType.MINUTE);

        FileUtils.overwrite("C:\\Users\\29002\\IdeaProjects\\valiant\\src\\test\\resources\\SA601.CZCE.csv",bars);
        System.out.println(1);
    }


}
