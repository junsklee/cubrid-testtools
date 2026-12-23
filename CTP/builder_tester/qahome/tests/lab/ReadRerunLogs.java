import com.nhncorp.qaresult.dao.VerifyRerunDAOImpl;
import com.nhncorp.qaresult.util.RerunConfig;
import com.nhncorp.qaresult.util.RerunLogs;

import java.io.File;
import java.io.FileInputStream;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * QAHome's own reader of rerun logs (the AI analysis and fix page use it) on a rerun that ran in Docker (check_rerun.sh):
 * it must take the case log's worker section for whole, count the traced comparison, and find the kept result.
 *
 * <p>args: webRoot rerun.properties; class path: the local QAHome's classes.
 */
public class ReadRerunLogs {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(args[1])) {
            p.load(in);
        }
        int item = Integer.parseInt(p.getProperty("item"));
        String dir = "shell/_qdr/still/cases/";
        String failed = "still-1 : NOK\ndiff out.log still.answer failed\nwhat still wrote   | right answer of still\n";
        RerunLogs.RepoFiles repo = RerunLogs.filesOf(Collections.singletonList(dir + "still.answer"));
        Map<String, Object> fix = RerunLogs.forFix(item, p.getProperty("build"), dir + "still.sh", failed, repo, new VerifyRerunDAOImpl(), RerunConfig.load(), new File(args[0]));
        List<Map<String, Object>> outputs = (List<Map<String, Object>>) fix.get("outputs");
        boolean ok = outputs != null && outputs.size() == 1 && "what still wrote\n".equals(outputs.get(0).get("text"))
            && (dir + "still.answer").equals(outputs.get(0).get("answer_path"));
        System.out.println((ok ? "  ok    " : "  WRONG ") + "QAHome's fix run finds the kept result of the failed comparison: " + fix);
        Map<String, Object> analysis = RerunLogs.forAnalysis(item, p.getProperty("build"), "shell", dir + "still.sh", failed, repo, new VerifyRerunDAOImpl(), RerunConfig.load(), new File(args[0]));
        String text = String.valueOf(analysis);
        boolean read = text.contains("in a comparison the fail log names as failed") && text.contains("the rerun's case log");
        System.out.println((read ? "  ok    " : "  WRONG ") + "QAHome's AI analysis reads the case log and the kept files (" + text.length() + " characters)");
        System.exit(ok && read ? 0 : 1);
    }
}
