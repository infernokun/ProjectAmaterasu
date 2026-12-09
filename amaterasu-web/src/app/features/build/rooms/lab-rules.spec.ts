import { RulesDraft, rulesChanged, rulesDraft, rulesFrom, rulesProblem, runFrom } from './lab-rules';

describe('lab rules', () => {
  const room = { opensAt: '2026-11-05T09:00:00Z', closesAt: '2026-11-05T11:00:00Z', freezeAt: null, answersPerMinute: 10 };

  it('starts with No time limit for a lab without a clock, keeping its answer rate', () => {
    const draft = rulesDraft({ opensAt: null, closesAt: null, freezeAt: null, answersPerMinute: null });
    expect(draft.clock).toBe('none');
    expect(draft.rate).toBe(0);
    expect(rulesFrom(draft)).toEqual({ opensAt: null, closesAt: null, freezeAt: null, answersPerMinute: 0 });
  });

  it('round-trips start and end times as instants', () => {
    const draft = rulesDraft(room);
    expect(draft.clock).toBe('times');
    expect(rulesChanged(draft, room)).toBeFalse();
    const rules = rulesFrom(draft);
    expect(rules.opensAt).toBe('2026-11-05T09:00:00.000Z');
    expect(rules.closesAt).toBe('2026-11-05T11:00:00.000Z');
    expect(rules.answersPerMinute).toBe(10);
  });

  it('opens for a while from now', () => {
    const draft: RulesDraft = { ...rulesDraft(room), clock: 'duration', amount: 2, unit: 'hours' };
    const now = Date.parse('2026-11-05T12:00:00Z');
    expect(rulesFrom(draft, now)).toEqual(jasmine.objectContaining({
      opensAt: '2026-11-05T12:00:00.000Z', closesAt: '2026-11-05T14:00:00.000Z',
    }));
    expect(rulesChanged(draft, room)).toBeTrue();
  });

  it('notices changes and says what is wrong', () => {
    const draft = rulesDraft(room);
    expect(rulesChanged({ ...draft, clock: 'none' }, room)).toBeTrue();
    expect(rulesChanged({ ...draft, rate: 5 }, room)).toBeTrue();
    expect(rulesProblem({ ...draft, closes: draft.opens })).toBe('The lab has to close after it opens.');
    expect(rulesProblem({ ...draft, opens: '', closes: '' })).toContain('No time limit');
    expect(rulesProblem({ ...draft, clock: 'duration', amount: 0 })).toBe('Say how long the lab stays open.');
    expect(rulesProblem({ ...draft, rate: -1 })).toContain('Answers per minute');
    expect(rulesProblem(draft)).toBeNull();
  });

  it('starts and stops the lab on its clock by default, and prepares the roster 10 minutes early', () => {
    const draft = rulesDraft(room);
    expect(runFrom(draft)).toEqual({ autoRun: true, prepareLeadMinutes: 10 });
    expect(runFrom(rulesDraft({ ...room, autoRun: false, prepareLeadMinutes: 45 }))).toEqual({ autoRun: false, prepareLeadMinutes: 45 });
    expect(rulesChanged({ ...draft, autoRun: false }, room)).toBeTrue();
    expect(rulesChanged({ ...draft, prepareLead: 20 }, room)).toBeTrue();
    expect(rulesProblem({ ...draft, prepareLead: 241 })).toContain('0 to 240');
    expect(rulesProblem({ ...draft, prepareLead: 1.5 })).toContain('0 to 240');
    expect(rulesProblem({ ...draft, prepareLead: 0 })).toBeNull();
  });
});
