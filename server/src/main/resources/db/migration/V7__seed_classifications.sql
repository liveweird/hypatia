-- A starting vocabulary; administrators edit, extend or delete it freely.
INSERT INTO classifications (key, name, category, description, color, position) VALUES
    ('public', 'Public', 'CONFIDENTIALITY', 'May be shown to anyone.', 'gray', 1),
    ('internal', 'Internal', 'CONFIDENTIALITY', 'For people inside the company.', 'blue', 2),
    ('confidential', 'Confidential', 'CONFIDENTIALITY', 'For people who need it for their work.', 'orange', 3),
    ('restricted', 'Restricted', 'CONFIDENTIALITY', 'For named people only; a leak causes serious harm.', 'red', 4),
    ('gdpr-personal', 'GDPR: personal data', 'REGULATION', 'Relates to an identified or identifiable person (GDPR Art. 4).', 'violet', 5),
    ('gdpr-special', 'GDPR: special category', 'REGULATION', 'Health, biometrics, beliefs and the other categories of GDPR Art. 9.', 'grape', 6),
    ('pci-dss-cardholder', 'PCI DSS: cardholder data', 'REGULATION', 'Card number, cardholder name, expiry date, service code.', 'teal', 7),
    ('pci-dss-sensitive', 'PCI DSS: sensitive authentication data', 'REGULATION', 'Card verification codes, PINs, full track data. Never stored after authorization.', 'cyan', 8),
    ('secret', 'Credential or secret', 'OTHER', 'Passwords, keys and tokens, hashed or not.', 'dark', 9);
