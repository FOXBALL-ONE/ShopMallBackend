const en = {
  seoTitle: 'Product | Pelissa', seoDescription: 'Explore the Pelissa collection.',
  loading: 'Loading product', unavailable: 'Product unavailable', retry: 'Try again',
  breadcrumb: 'Breadcrumb', home: 'Home', shopAll: 'Shop all',
  viewImage: 'View image {number}', openImage: 'Open larger product image', preview: 'Product image preview', closeImage: 'Close image preview',
  addFavorite: 'Add to favorites', removeFavorite: 'Remove from favorites',
  chooseOptions: 'Choose your options', clearAll: 'Clear all', clearAllTitle: 'Clear all selected options', clearOption: 'Clear {name} selection',
  size: 'Size', color: 'Color', sku: 'SKU', none: 'None / not applicable', yes: 'Yes', no: 'No',
  available: 'Available', soldOutSelection: 'Sold out for the current selection', unavailableSelection: 'Unavailable with the current selection',
  decrease: 'Decrease quantity', increase: 'Increase quantity',
  added: 'Added', addToCart: 'Add to cart', soldOut: 'Sold out', selectOptions: 'Select options',
  returnConditions: 'For a change-of-mind return, contact order support within 30 days of delivery. Keep items unworn, with original tags and any hygiene seals or liners intact. Final-sale items are excluded.',
  returnIssues: 'If an item arrives damaged, defective, or different from what you ordered, contact order support.',
  returnPolicyLink: 'Shipping & returns',
  stock: '{count} in stock · {sku}', addedTitle: 'Added to cart', addedCopy: 'Added {count} × {name} to your cart.',
  addFailed: 'We could not add this item to your cart.', cartNotUpdated: 'Cart not updated',
  cartLimitReached: 'Cart limit reached', cartQuantityChanged: 'Your cart quantity changed. Review how many you can still add.',
  details: 'Details', design: 'Design', care: 'Care', relatedEyebrow: 'More to explore', relatedTitle: 'You may also like',
  definitionsFallback: 'Options are shown from the available product variants.',
}

type DetailMessages = Record<keyof typeof en, string>

const zh: DetailMessages = {
  seoTitle: '商品详情 | Pelissa', seoDescription: '探索 Pelissa 商品目录。',
  loading: '正在加载商品', unavailable: '商品暂不可用', retry: '重试',
  breadcrumb: '当前位置', home: '首页', shopAll: '全部商品',
  viewImage: '查看第 {number} 张图片', openImage: '查看商品大图', preview: '商品图片预览', closeImage: '关闭图片预览',
  addFavorite: '添加收藏', removeFavorite: '取消收藏',
  chooseOptions: '选择商品规格', clearAll: '全部清除', clearAllTitle: '清除所有已选规格', clearOption: '清除{name}选择',
  size: '尺码', color: '颜色', sku: '商品 SKU', none: '无 / 不适用', yes: '是', no: '否',
  available: '有货', soldOutSelection: '当前规格组合已售罄', unavailableSelection: '当前规格组合不可用',
  decrease: '减少数量', increase: '增加数量',
  added: '已添加', addToCart: '加入购物车', soldOut: '已售罄', selectOptions: '请选择规格',
  returnConditions: '如因改变心意申请退货，请在签收后 30 天内联系订单售后。商品须未穿着，原吊牌及随附的卫生封条或衬垫须保持完好。标注为最终销售的商品不适用此类退货。',
  returnIssues: '收到破损、有瑕疵或错发的商品，请联系订单售后。',
  returnPolicyLink: '配送与退货',
  stock: '库存 {count} 件 · {sku}', addedTitle: '已加入购物车', addedCopy: '已将 {count} 件{name}加入购物车。',
  addFailed: '暂时无法将此商品加入购物车。', cartNotUpdated: '购物车未更新',
  cartLimitReached: '购物车已达此规格上限', cartQuantityChanged: '购物车数量已变化，请确认该规格还能加入多少件。',
  details: '商品详情', design: '设计细节', care: '洗护说明', relatedEyebrow: '继续探索', relatedTitle: '你可能也喜欢',
  definitionsFallback: '当前按商品已有规格展示选项。',
}

const ru: DetailMessages = {
  seoTitle: 'Товар | Pelissa', seoDescription: 'Откройте коллекцию Pelissa.',
  loading: 'Загрузка товара', unavailable: 'Товар недоступен', retry: 'Повторить',
  breadcrumb: 'Навигационная цепочка', home: 'Главная', shopAll: 'Все товары',
  viewImage: 'Посмотреть изображение {number}', openImage: 'Увеличить изображение товара', preview: 'Просмотр изображения товара', closeImage: 'Закрыть изображение',
  addFavorite: 'В избранное', removeFavorite: 'Убрать из избранного',
  chooseOptions: 'Выберите параметры', clearAll: 'Сбросить всё', clearAllTitle: 'Сбросить все выбранные параметры', clearOption: 'Сбросить выбор: {name}',
  size: 'Размер', color: 'Цвет', sku: 'Артикул', none: 'Нет / не применимо', yes: 'Да', no: 'Нет',
  available: 'В наличии', soldOutSelection: 'Выбранное сочетание распродано', unavailableSelection: 'Такое сочетание недоступно',
  decrease: 'Уменьшить количество', increase: 'Увеличить количество',
  added: 'Добавлено', addToCart: 'В корзину', soldOut: 'Распродано', selectOptions: 'Выберите параметры',
  returnConditions: 'Если вы передумали, обратитесь в службу поддержки по заказу в течение 30 дней после доставки. Изделия должны быть неношеными, с оригинальными бирками и неповреждёнными гигиеническими пломбами или вкладышами, если они были. Это условие не распространяется на товары с пометкой Final Sale.',
  returnIssues: 'Если вы получили повреждённый, бракованный или другой товар, обратитесь в службу поддержки по заказу.',
  returnPolicyLink: 'Доставка и возврат',
  stock: 'В наличии: {count} · {sku}', addedTitle: 'Добавлено в корзину', addedCopy: 'В корзину добавлено: {name} × {count}.',
  addFailed: 'Не удалось добавить товар в корзину.', cartNotUpdated: 'Корзина не обновлена',
  cartLimitReached: 'Достигнут лимит корзины', cartQuantityChanged: 'Количество в корзине изменилось. Проверьте, сколько единиц ещё можно добавить.',
  details: 'Описание', design: 'Детали дизайна', care: 'Уход', relatedEyebrow: 'Больше интересного', relatedTitle: 'Вам также может понравиться',
  definitionsFallback: 'Параметры показаны по доступным вариантам товара.',
}

/** May also be merged by useStorefrontI18n when a locale is already loaded. */
export const catalogDetailMessages = {
  'en-US': { productDetail: en },
  'zh-CN': { productDetail: zh },
  'ru-RU': { productDetail: ru },
}
