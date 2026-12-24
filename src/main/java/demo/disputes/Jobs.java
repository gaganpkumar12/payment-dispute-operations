package demo.disputes;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Jobs {
    record Claim(String id, int attempt, String packet) {}
    private final JdbcTemplate db;
    private final Cases cases;
    Jobs(JdbcTemplate db, Cases cases) { this.db=db; this.cases=cases; }

    @Transactional
    public Optional<Claim> claim() {
        var claims = db.query("""
            with candidate as (
              select case_id from submission_job where next_run<=clock_timestamp()
              order by next_run,case_id limit 1 for update skip locked
            )
            update submission_job j set attempts=attempts+1,next_run=clock_timestamp()+interval '10 seconds'
            from candidate c,dispute d where j.case_id=c.case_id and d.id=c.case_id
            returning j.case_id,j.attempts,d.approved::text
            """, (r,n)->new Claim(r.getString(1),r.getInt(2),r.getString(3)));
        claims.forEach(c -> cases.audit(c.id,"ATTEMPT",Integer.toString(c.attempt)));
        return claims.stream().findFirst();
    }

    @Transactional
    public void finish(Claim c, String state, String receipt) {
        if (db.update("delete from submission_job where case_id=? and attempts=?",c.id,c.attempt)==0) return;
        db.update("update dispute set state=?,receipt=? where id=?",state,receipt,c.id);
        cases.audit(c.id,state,receipt == null ? "Deadline passed before acceptance" : receipt);
    }

    @Transactional
    public void retry(Claim c, String reason) {
        long seconds = Math.min(120,1L << Math.min(c.attempt,7));
        if (db.update("update submission_job set next_run=clock_timestamp()+make_interval(secs=>?) where case_id=? and attempts=?",
                seconds,c.id,c.attempt)>0) cases.audit(c.id,"RETRY",reason);
    }

    @Transactional
    public void expireOpen() {
        db.queryForList("""
            update dispute set state='EXPIRED' where state='OPEN' and deadline<=clock_timestamp() returning id
            """,String.class).forEach(id -> cases.audit(id,"EXPIRED","Review deadline elapsed"));
    }
}
