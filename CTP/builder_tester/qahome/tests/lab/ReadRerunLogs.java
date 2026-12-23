import com.nhncorp.lucy.common.util.DataMap;
import com.nhncorp.qaresult.dao.VerifyRerunDAO;
import com.nhncorp.qaresult.util.RerunConfig;
import com.nhncorp.qaresult.util.RerunLogs;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * QAHome's own reader of rerun logs (the AI analysis and fix page use it) on a rerun that ran in Docker (check_rerun.sh):
 * it must take the case log's worker section for whole, count the traced comparison, and find the kept result.
 *
 * <p>args: webRoot rerun.properties databaseUrl; class path: the local QAHome's classes and libraries.
 */
public class ReadRerunLogs {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(args[1])) {
            p.load(in);
        }
        int item = Integer.parseInt(p.getProperty("item"));
        VerifyRerunDAO dao = dao(args[2]);
        String dir = "shell/_qdr/still/cases/";
        String failed = "still-1 : NOK\ndiff out.log still.answer failed\nwhat still wrote   | right answer of still\n";
        RerunLogs.RepoFiles repo = RerunLogs.filesOf(Collections.singletonList(dir + "still.answer"));
        Map<String, Object> fix = RerunLogs.forFix(item, p.getProperty("build"), dir + "still.sh", failed, repo, dao, RerunConfig.load(), new File(args[0]));
        List<Map<String, Object>> outputs = (List<Map<String, Object>>) fix.get("outputs");
        boolean ok = outputs != null && outputs.size() == 1 && "what still wrote\n".equals(outputs.get(0).get("text"))
            && (dir + "still.answer").equals(outputs.get(0).get("answer_path"));
        System.out.println((ok ? "  ok    " : "  WRONG ") + "QAHome's fix run finds the kept result of the failed comparison: " + fix);
        Map<String, Object> analysis = RerunLogs.forAnalysis(item, p.getProperty("build"), "shell", dir + "still.sh", failed, repo, dao, RerunConfig.load(), new File(args[0]));
        String text = String.valueOf(analysis);
        boolean read = text.contains("in a comparison the fail log names as failed") && text.contains("the rerun's case log");
        System.out.println((read ? "  ok    " : "  WRONG ") + "QAHome's AI analysis reads the case log and the kept files (" + text.length() + " characters)");
        System.exit(ok && read ? 0 : 1);
    }

    /** The one query the reader makes (selectFinishedRerunsOfItem); QAHome's own SQL layer starts only in its web server. */
    private static VerifyRerunDAO dao(String url) {
        return (VerifyRerunDAO) Proxy.newProxyInstance(ReadRerunLogs.class.getClassLoader(), new Class<?>[] {VerifyRerunDAO.class}, (self, method, a) -> {
            if (!method.getName().equals("findFinishedRerunsOfItem")) throw new UnsupportedOperationException(method.getName());
            Class.forName("cubrid.jdbc.driver.CUBRIDDriver");
            List<DataMap> rows = new ArrayList<>();
            try (Connection c = DriverManager.getConnection(url, "dba", "");
                 ResultSet r = c.createStatement().executeQuery("select r.id, r.batch_id, r.status, r.log_file, r.message, b.build_id, b.node, b.tc_commit,"
                     + " to_char(r.finished_at, 'yyyy-mm-dd hh24:mi:ss') as finished_at from verify_rerun r, verify_rerun_batch b where r.batch_id = b.id"
                     + " and b.tc_ref is null and b.scope <> 'FIX' and r.verify_item_id = " + a[0]
                     + " and r.status in ('PASS', 'FAIL', 'ERROR') and r.log_file is not null and r.log_file <> '' order by r.id desc")) {
                while (r.next()) {
                    DataMap m = new DataMap();
                    for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) m.put(r.getMetaData().getColumnLabel(i).toLowerCase(), r.getObject(i));
                    rows.add(m);
                }
            }
            return rows;
        });
    }
}
