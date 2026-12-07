-- Silver via Stricken (Dec 2026): a tier can let Stricken stand in for the faction perk.
-- Silver = 10/10 merits + (Hospitalization X or Stricken). Gold is unchanged.
ALTER TABLE tier ADD COLUMN stricken_for_perk BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE tier SET stricken_for_perk = TRUE
WHERE name = 'Silver' AND requires_merits AND requires_perk AND NOT requires_stricken;
