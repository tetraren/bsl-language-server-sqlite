import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync, realpathSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

// Relative to src/ in the immutable ERP EDT export. Hashes include original line endings.
const sources = {
  party: ['Catalogs/Контрагенты/ObjectModule.bsl', '87bf0b55324d86878c9936144c93c926f23af916e971ea44f884abebfee10c61'],
  partner: ['Catalogs/Партнеры/ObjectModule.bsl', '24df053daca0134e2fd380a613b005228dc47b5e65555577c4956ad825054dec'],
  order: ['Documents/ЗаказКлиента/ObjectModule.bsl', 'aadca3a4430594a297d0a70a9060bb6e65640c2410e2f9d98052669ef78ce9aa'],
  sale: ['Documents/РеализацияТоваровУслуг/ObjectModule.bsl', 'a6ad4af4fc67d20d65d1e2d6083c2a2088c1c713cee9b8791e10013dd85b9bde'],
  partners: ['CommonModules/ПартнерыИКонтрагенты/Module.bsl', 'f6e8639849887fc9cce571824e7ff6828de2ee6a7dcb31d8db066d4763fdff74'],
  sales: ['CommonModules/Продажи/Module.bsl', '13e9727dedb231072a7896c7b77c48e314b5994a5aed7f0c932de49c26653145'],
  orderMetadata: ['Documents/ЗаказКлиента/ЗаказКлиента.mdo', '0d7d0de7b543e1f154173d2ec767ac0f96d7c97b4a2c41a7fab0f0c5d41a7eb5'],
};

export function prepare(workspace, metadataCatalog = false) {
  const files = {};
  const lines = {};
  const canonical = {};
  for (const [key, [relative, hash]] of Object.entries(sources)) {
    files[key] = path.join(workspace, 'src', relative);
    const bytes = readFileSync(files[key]);
    assert.equal(createHash('sha256').update(bytes).digest('hex'), hash, relative);
    lines[key] = bytes.toString('utf8').split(/\r?\n/);
    canonical[key] = realpathSync.native(files[key]);
  }
  // Published line numbers are one-based. JavaScript string offsets are UTF-16 as in LSP.
  function at(key, line, token) {
    const source = lines[key][line - 1];
    const column = source?.indexOf(token) ?? -1;
    assert(column >= 0 && column === source.lastIndexOf(token), [key, line, token].join(' '));
    return { file: files[key], line: line - 1, character: column + 1 };
  }
  function covers(location, key, line, token) {
    const point = at(key, line, token);
    const range = location.selectionRange ?? location.range;
    const located = fileURLToPath(location.uri);
    return (path.relative(canonical[key], located) === '' || path.relative(files[key], located) === '')
      && range.startLine === point.line && range.endLine === point.line
      && range.startCharacter <= point.character && point.character < range.endCharacter;
  }
  const steps = [];
  let question;
  function ask(text) { question = text; }
  function step(tool, args, check) { steps.push({ question, tool, args, check }); }
  function body(key, name, evidence) {
    step('symbol_text', { file: files[key], name }, value => {
      assert.equal(value.matchesCount, 1);
      assert.equal(value.matches.length, 1);
      const method = value.matches[0];
      assert.equal(method.name, name);
      assert.equal(method.scope, '$module');
      for (const fragment of evidence) assert(method.text.includes(fragment), fragment);
    });
  }
  function definition(from, line, token, to, declaration) {
    at(to, declaration, token);
    step('definition', at(from, line, token), value => {
      assert.equal(value.definitions.length, 1);
      assert(covers(value.definitions[0], to, declaration, token), files[to] + '#' + declaration);
    });
  }
  function callers(key, line, token, witnesses) {
    for (const [file, number] of witnesses) at(file, number, token);
    step('find_references', at(key, line, token), value => {
      assert.equal(value.referencesCount, value.references.length);
      for (const [file, number] of witnesses) {
        assert(value.references.some(hit => covers(hit, file, number, token)), file + '#' + number);
      }
    });
  }

  const fill = 'ОбработкаЗаполнения';
  const getParty = 'ПолучитьКонтрагентаПартнераПоУмолчанию';
  const fillParty = 'ЗаполнитьКонтрагентаПартнераПоУмолчанию';
  const fillOrder = 'ПриОбработкеЗаполненияЗаказаКлиента';
  const fromOffer = 'ЗаполнитьЗаказаКлиентаНаОснованииКоммерческогоПредложенияКлиенту';
  const fromOrder = 'ЗаполнитьДокументНаОснованииЗаказаКлиента';

  ask('При создании контрагента из партнёра откуда берутся наименование и признак физлица? Когда полное наименование заменяется?');
  body('party', fill, ['ДанныеЗаполнения.Свойство("Партнер") И ЗначениеЗаполнено(ДанныеЗаполнения.Партнер)',
    'НаименованиеПолное = ПартнерВладелец.НаименованиеПолное',
    'ПартнерВладелец.ЭтоФизЛицо ИЛИ Партнер = Справочники.Партнеры.РозничныйПокупатель',
    'ЮрФизЛицо = Перечисления.ЮрФизЛицо.ФизЛицо',
    'И Не ПустаяСтрока(ДанныеЗаполнения.СокращенноеНаименование) Тогда',
    'НаименованиеПолное = ДанныеЗаполнения.СокращенноеНаименование']);

  ask('Какие ссылочные типы у клиента и контрагента в шапке заказа? В карточке заказа это разные реквизиты?');
  const typeName = 'ДокументОбъект.ЗаказКлиента';
  step('type_info', { typeName, fileType: 'BSL' }, value => {
    assert.equal(value.name, typeName);
    for (const [name, type] of [['Партнер', 'СправочникСсылка.Партнеры'], ['Контрагент', 'СправочникСсылка.Контрагенты']]) {
      assert(value.properties.some(p => p.name === name && p.types.includes(type)), name + ' → ' + type);
    }
  });

  ask('Когда пометка удаления партнёра переносится на контрагента и какой метод подбирает его по умолчанию?');
  body('partner', 'ПередЗаписью', ['Если Не ЭтоНовый() И Не ЭтоГруппа Тогда',
    'Если ПометкаУдаления <> ПометкаУдаленияДоЗаписи Тогда', 'ПолучитьФункциональнуюОпцию("ИспользоватьПартнеровКакКонтрагентов")',
    'Если НЕ КонтрагентПартнера.Пустая() Тогда', 'УстановитьПометкуУдаления(ПометкаУдаления)']);
  definition('partner', 91, getParty, 'partners', 11);
  body('partners', getParty, ['Справочники.Контрагенты.ПустаяСсылка()', 'ПакетнаяОбработкаТабличнойЧастиСервер.ОбработатьСтрокуТЧ(',
    'Возврат ДанныеСтроки.Контрагент']);

  ask('Если поменять выбор контрагента по умолчанию, где это затронет заказ и реализацию? Когда сохраняется уже выбранный контрагент?');
  body('partners', fillParty, ['ПерезаполнятьКонтрагента = Ложь', 'ПерезаполнятьКонтрагента Или Не ЗначениеЗаполнено (Контрагент)',
    'Если КонтрагентДоступенДляВыбораДляПартнера(Партнер, Контрагент) Тогда', 'Возврат;',
    'Если КонтрагентПоУмолчанию <> Неопределено Тогда', 'Контрагент = КонтрагентПоУмолчанию']);
  callers('partners', 36, fillParty, [['order', 133], ['order', 263], ['order', 267], ['order', 988], ['sale', 502], ['sale', 655]]);
  definition('order', 133, fillParty, 'partners', 36);
  definition('sale', 502, fillParty, 'partners', 36);

  ask('Заказ вводят по партнёру или по коммерческому предложению. В каких ветках различается заполнение и откуда в заказ попадут клиент и валюта предложения?');
  body('order', fill, ['Тип("СправочникСсылка.Партнеры")', 'ЗаполнитьДокументНаОснованииПартнера(ДанныеЗаполнения)',
    'Продажи.ПриОбработкеЗаполненияЗаказаКлиента(ЭтотОбъект, ДанныеЗаполнения']);
  definition('order', 627, fillOrder, 'sales', 952);
  body('sales', fillOrder, ['Тип("ДокументСсылка.КоммерческоеПредложениеКлиенту")', fromOffer + '(ДокументОбъект, ДанныеЗаполнения)']);
  definition('sales', 955, fromOffer, 'sales', 1159);
  body('sales', fromOffer, ['КоммерческоеПредложениеКлиенту.Клиент КАК Партнер', 'КоммерческоеПредложениеКлиенту.Валюта КАК Валюта']);
  callers('sales', 952, fillOrder, [['order', 627], ['order', 1047]]);
  step('call_hierarchy', at('sales', 952, fillOrder), value => {
    assert.equal(value.target?.name, fillOrder);
    assert(value.outgoing.some(call => call.item.name === fromOffer && covers(call.item, 'sales', 1159, fromOffer)), fromOffer);
  });

  ask('Реализация создаётся по заказу из списка распоряжений. Где передаются склад отгрузки и основание, и допускается ли непроведённый заказ по умолчанию?');
  body('sale', fill, ['ДанныеЗаполнения.Свойство("ДокументОснование")', 'Тип("ДокументСсылка.ЗаказКлиента")',
    'Тип("ДокументСсылка.ЗаявкаНаВозвратТоваровОтКлиента")', 'Тип("Массив")', 'ДанныеЗаполнения.Свойство("СкладОтгрузки", СкладОтгрузки)',
    fromOrder + '(ДанныеЗаполнения.ДокументОснование,']);
  definition('sale', 1011, fromOrder, 'sale', 1557);
  body('sale', fromOrder, ['ВводитьНаОснованииНепроведенного = Ложь',
    'ПараметрыОформления.Свойство("ВводитьНаОснованииНепроведенного", ВводитьНаОснованииНепроведенного)',
    'Запрос.УстановитьПараметр("ЗаказКлиента", ДокументОснование)',
    'Запрос.УстановитьПараметр("ВводитьНаОснованииНепроведенного", ВводитьНаОснованииНепроведенного)']);
  callers('sale', 1557, fromOrder, [['sale', 1011]]);

  ask('Можно ли вызвать обработчик коммерческого предложения как собственный метод модуля заказа, или его реализация только в общем модуле Продажи?');
  step('symbol_text', { file: files.order, name: fillOrder }, value => {
    assert.equal(value.matchesCount, 0);
    assert.deepEqual(value.matches, []);
  });
  definition('order', 1047, fillOrder, 'sales', 952);

  ask('При изменении подбора контрагента какой тип ожидается у параметра Партнер и что показывает подсказка у вызова функции подбора?');
  step('type_at_position', at('partners', 38, 'Партнер'), value => {
    assert(value.types.includes('СправочникСсылка.Партнеры'), 'Тип параметра из документации процедуры');
  });
  step('hover', at('partners', 47, getParty), value => {
    assert(value.contents?.includes(getParty), 'Имя вызываемой функции в подсказке');
  });

  if (metadataCatalog) {
    ask('Какие свойства доступны на ссылке партнёра в русском и английском интерфейсах?');
    for (const [prefix, language] of [['СправочникСсылка', 'RU'], ['CatalogRef', 'EN']]) {
      step('type_info', { typeName: prefix + '.Партнеры', fileType: 'BSL', language }, value => {
        assert.equal(value.name, 'СправочникСсылка.Партнеры');
        assert(value.properties.length > 0);
      });
    }
    ask('Какой тип у ключа структуры «Партнер» и какую подсказку даёт ключевое слово Возврат?');
    step('type_at_position', at('partners', 14, '"Партнер"'), value => {
      assert.deepEqual(value.types, ['Строка']);
    });
    step('hover', at('partners', 25, 'Возврат'), value => {
      assert(value.contents?.includes('Возврат'));
    });
  }
  return steps;
}
