alter table agent_run
    add column sufficiency_judge json null after stage_timings;