-- Invalidate the previously published example on installations that still have it.
DELETE FROM tokens
WHERE sha256(convert_to(value, 'UTF8')) = decode('1bb5921c1ec10474f704592de88746bc7cc7ef6e74c51462c10f88152134d174', 'hex');
